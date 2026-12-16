package loadgen

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"math/rand/v2"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"bank/benchmarks/pkg/faultproxy"
)

type activeHold struct {
	AuthID    string
	CustIdx   int
	Remaining int64
	Book      string
}

type Runner struct {
	cfg      Config
	manifest ScaleManifest
	tokens   *TokenProvider
	client   *http.Client
	runTag   string

	mu            sync.Mutex
	holds         []activeHold
	writesMs      []float64
	readsMs       []float64
	latByBook     map[string][]float64
	latByLang     map[string][]float64
	declines      map[string]int
	cmdCounts     map[string]int
	bookCounts    map[string]int
	langCounts    map[string]int
	effectsWriter *bufio.Writer
	effectsFile   *os.File

	scheduled     atomic.Int64
	dispatched    atomic.Int64
	late          atomic.Int64
	skipped       atomic.Int64
	readsExec     atomic.Int64
	writeTechErrs atomic.Int64
	readTechErrs  atomic.Int64
	bizDeclines   atomic.Int64
	primaryBrCmds atomic.Int64
	seq           atomic.Int64

	tillsByBook map[string][]TillInfo
	custsByBr0  []int
}

func LoadManifest(path string) (ScaleManifest, error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return ScaleManifest{}, err
	}
	var m ScaleManifest
	if err := json.Unmarshal(raw, &m); err != nil {
		return ScaleManifest{}, err
	}
	if len(m.ActiveCustomers) < 2 {
		return ScaleManifest{}, fmt.Errorf("manifest needs at least 2 activeCustomers")
	}
	return m, nil
}

func NewRunner(cfg Config) (*Runner, error) {
	m, err := LoadManifest(cfg.ManifestPath)
	if err != nil {
		return nil, err
	}
	tag := cfg.RunTag
	if tag == "" {
		tag = fmt.Sprintf("r1-%d", time.Now().UTC().UnixNano())
	}
	if cfg.Concurrency < 1 {
		cfg.Concurrency = 10
	}
	if cfg.Rate <= 0 {
		cfg.Rate = 5
	}
	if cfg.Duration <= 0 {
		cfg.Duration = 10 * time.Second
	}

	var effFile *os.File
	var effW *bufio.Writer
	if cfg.OutEffects != "" {
		if err := os.MkdirAll(filepath.Dir(cfg.OutEffects), 0o700); err != nil {
			return nil, err
		}
		effFile, err = os.OpenFile(cfg.OutEffects, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
		if err != nil {
			return nil, err
		}
		effW = bufio.NewWriterSize(effFile, 64*1024)
	}

	r := &Runner{
		cfg:        cfg,
		manifest:   m,
		tokens:     NewTokenProvider(cfg.Issuer),
		runTag:     tag,
		latByBook:  make(map[string][]float64),
		latByLang:  make(map[string][]float64),
		declines:   make(map[string]int),
		cmdCounts:  make(map[string]int),
		bookCounts: make(map[string]int),
		langCounts: make(map[string]int),
		effectsFile: effFile,
		effectsWriter: effW,
		tillsByBook: make(map[string][]TillInfo),
		client: &http.Client{
			Timeout: 20 * time.Second,
			Transport: &http.Transport{
				MaxIdleConns:        max(256, cfg.Concurrency*2),
				MaxIdleConnsPerHost: max(256, cfg.Concurrency*2),
				IdleConnTimeout:     60 * time.Second,
			},
		},
	}
	for _, till := range m.Tills {
		r.tillsByBook[till.Book] = append(r.tillsByBook[till.Book], till)
	}
	br0 := ""
	if len(m.BranchIDs) > 0 {
		br0 = m.BranchIDs[0]
	}
	for i, c := range m.ActiveCustomers {
		if c.BranchID == br0 {
			r.custsByBr0 = append(r.custsByBr0, i)
		}
	}
	return r, nil
}

func (r *Runner) Close() {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.effectsWriter != nil {
		_ = r.effectsWriter.Flush()
	}
	if r.effectsFile != nil {
		_ = r.effectsFile.Close()
	}
}

func (r *Runner) WarmAuth(ctx context.Context) error {
	for _, c := range r.manifest.ActiveCustomers {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if _, err := r.tokens.GetToken(c.Username, c.Password); err != nil {
			return err
		}
	}
	for _, t := range r.manifest.Tills {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if _, err := r.tokens.GetToken(t.Username, t.Password); err != nil {
			return err
		}
	}
	return nil
}

func (r *Runner) Execute(ctx context.Context) (CapacityReport, error) {
	if err := r.WarmAuth(ctx); err != nil {
		return CapacityReport{}, fmt.Errorf("auth warmup failed: %w", err)
	}

	sse := NewSseTracker(r.cfg.BaseURL, r.tokens, r.manifest.ActiveCustomers, r.cfg.SsePairs)
	sseCtx, sseCancel := context.WithCancel(ctx)
	sseWg, err := sse.Start(sseCtx)
	if err != nil {
		sseCancel()
		return CapacityReport{}, err
	}

	// Pre-seed 20 card holds outside measurement window so capture/release slots have live holds from tick 0.
	r.seedInitialHolds(ctx, 20)

	startWall := time.Now()
	if err := r.runOpenLoopWindow(ctx, r.cfg.Rate, r.cfg.Duration, sse, true); err != nil {
		sseCancel()
		sseWg.Wait()
		return CapacityReport{}, err
	}
	mainElapsed := time.Since(startWall)

	var hotspotSummary HotspotSummary
	if r.cfg.Hotspots {
		hotspotSummary = r.runHotspotContention(ctx)
	}

	// Let in-flight SSE events settle briefly.
	time.Sleep(1500 * time.Millisecond)
	sseSummary := sse.Summarize()
	sseCancel()
	sseWg.Wait()

	var satSteps []SaturationStepResult
	var lastPass, firstFail float64
	var recTechErrs int
	if r.cfg.SaturationSteps > 0 {
		satSteps, lastPass, firstFail, recTechErrs = r.runSaturationSuite(ctx)
	}

	var faultRes FaultDrillSummary
	if r.cfg.RunFaultDrill {
		faultRes = r.runCommitTimeoutDrill(ctx)
	}

	r.mu.Lock()
	if r.effectsWriter != nil {
		_ = r.effectsWriter.Flush()
	}
	wStats := ComputeLatencyStats(r.writesMs)
	rdStats := ComputeLatencyStats(r.readsMs)
	byBook := make(map[string]LatencyStats, len(r.latByBook))
	for k, v := range r.latByBook {
		byBook[k] = ComputeLatencyStats(v)
	}
	byLang := make(map[string]LatencyStats, len(r.latByLang))
	for k, v := range r.latByLang {
		byLang[k] = ComputeLatencyStats(v)
	}
	decCopy := copyMapInt(r.declines)
	cmdCopy := copyMapInt(r.cmdCounts)
	bookCopy := copyMapInt(r.bookCounts)
	langCopy := copyMapInt(r.langCounts)
	r.mu.Unlock()

	dispatched := int(r.dispatched.Load())
	techErrs := int(r.writeTechErrs.Load() + r.readTechErrs.Load())
	totalOps := dispatched + int(r.readsExec.Load())
	failRate := 0.0
	if totalOps > 0 {
		failRate = float64(techErrs) / float64(totalOps)
	}
	achRate := 0.0
	if mainElapsed.Seconds() > 0 {
		achRate = float64(dispatched) / mainElapsed.Seconds()
	}

	if r.cfg.Hotspots && dispatched > 0 {
		hotspotSummary.PrimaryBranchShare = round2(float64(r.primaryBrCmds.Load()) / float64(dispatched))
	}

	report := CapacityReport{
		TimestampUTC:           time.Now().UTC().Format(time.RFC3339),
		RunID:                  r.manifest.RunID,
		BaseURL:                r.cfg.BaseURL,
		TargetRate:             r.cfg.Rate,
		AchievedCommandRate:    round2(achRate),
		DurationSeconds:        round2(mainElapsed.Seconds()),
		Concurrency:            r.cfg.Concurrency,
		ScheduledCommands:      int(r.scheduled.Load()),
		DispatchedCommands:     dispatched,
		LateDispatches:         int(r.late.Load()),
		SkippedDispatches:      int(r.skipped.Load()),
		ReadsExecuted:          int(r.readsExec.Load()),
		WriteTechnicalErrors:   int(r.writeTechErrs.Load()),
		ReadTechnicalErrors:    int(r.readTechErrs.Load()),
		TechnicalFailureRate:   failRate,
		BusinessDeclinesTotal:  int(r.bizDeclines.Load()),
		BusinessDeclinesByCode: decCopy,
		CommandsByKind:         cmdCopy,
		CommandsByBook:         bookCopy,
		CommandsByLanguage:     langCopy,
		WriteLatency:           wStats,
		ReadLatency:            rdStats,
		LatencyByBook:          byBook,
		LatencyByLanguage:      byLang,
		SSE:                    sseSummary,
		Hotspots:               hotspotSummary,
		SaturationSteps:        satSteps,
		LastPassingRate:        lastPass,
		FirstFailingRate:       firstFail,
		RecoveryTechnicalErrs:  recTechErrs,
		FaultDrill:             faultRes,
	}
	return report, nil
}

func (r *Runner) seedInitialHolds(ctx context.Context, count int) {
	for i := 0; i < count; i++ {
		if ctx.Err() != nil {
			return
		}
		_, _, _, _ = r.doCardAuth(ctx, i%len(r.manifest.ActiveCustomers), 100000+i, true)
	}
}

type scheduledJob struct {
	ord         int
	scheduledAt time.Time
}

func (r *Runner) runOpenLoopWindow(ctx context.Context, rate float64, dur time.Duration, sse *SseTracker, countStats bool) error {
	jobs := make(chan scheduledJob, max(r.cfg.Concurrency*4, 128))
	var wg sync.WaitGroup
	for w := 0; w < r.cfg.Concurrency; w++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := range jobs {
				if time.Since(j.scheduledAt) > time.Second && countStats {
					r.late.Add(1)
				}
				if countStats {
					r.dispatched.Add(1)
				}
				r.executeMixedCommand(ctx, j.ord, sse, countStats)
			}
		}()
	}

	interval := time.Duration(float64(time.Second) / rate)
	if interval < time.Microsecond {
		interval = time.Microsecond
	}
	totalCmds := int(rate * dur.Seconds())
	if totalCmds < 1 {
		totalCmds = 1
	}
	start := time.Now()
	for i := 0; i < totalCmds; i++ {
		if ctx.Err() != nil {
			break
		}
		target := start.Add(time.Duration(i) * interval)
		if wait := time.Until(target); wait > 0 {
			select {
			case <-ctx.Done():
			case <-time.After(wait):
			}
		}
		if ctx.Err() != nil {
			break
		}
		if countStats {
			r.scheduled.Add(1)
		}
		select {
		case jobs <- scheduledJob{ord: int(r.seq.Add(1)), scheduledAt: target}:
		default:
			if countStats {
				r.skipped.Add(1)
			}
		}
	}
	close(jobs)
	wg.Wait()
	return nil
}

// SelectCommandKind implements exact SCALE.md §29 mix (40/20/15/5/10/10 over 20-command cycles).
func SelectCommandKind(ord int) string {
	slot := ord % 20
	switch {
	case slot < 8:
		return "transfer"
	case slot < 12:
		return "card_auth"
	case slot < 15:
		return "card_capture"
	case slot == 15:
		return "card_release"
	case slot < 18:
		return "cash_op"
	default:
		return "external_peer"
	}
}

func (r *Runner) pickCustomerIdx(ord int) int {
	if r.cfg.Hotspots && len(r.custsByBr0) > 0 && ord%2 == 0 {
		return r.custsByBr0[(ord/2)%len(r.custsByBr0)]
	}
	return ord % len(r.manifest.ActiveCustomers)
}

func (r *Runner) executeMixedCommand(ctx context.Context, ord int, sse *SseTracker, countStats bool) {
	kind := SelectCommandKind(ord)
	lang := "en"
	if ord%2 == 1 {
		lang = "ar"
	}
	cIdx := r.pickCustomerIdx(ord)
	cust := r.manifest.ActiveCustomers[cIdx]
	if countStats && len(r.manifest.BranchIDs) > 0 && cust.BranchID == r.manifest.BranchIDs[0] {
		r.primaryBrCmds.Add(1)
	}

	var status int
	var latMs float64
	var bookLabel = cust.Book
	var decCode string
	var err error

	switch kind {
	case "transfer":
		// If sse != nil and periodically hit a monitored SSE pair for real pair latency verification!
		if sse != nil && ord%4 == 0 {
			if pair, ok := sse.PairForSlot(ord / 4); ok {
				var instID string
				tStart := time.Now()
				status, latMs, bookLabel, instID, decCode, err = r.doTransfer(ctx, ord, pair.SenderIdx, pair.ReceiverIdx, 500, countStats)
				if err == nil && status >= 200 && status < 300 && instID != "" {
					sse.RegisterTransfer(instID, pair.SenderIdx, pair.ReceiverIdx, pair.Language, tStart)
				}
				lang = pair.Language
			} else {
				dst := (cIdx + 1) % len(r.manifest.ActiveCustomers)
				status, latMs, bookLabel, _, decCode, err = r.doTransfer(ctx, ord, cIdx, dst, 500, countStats)
			}
		} else {
			dst := (cIdx + 1 + (ord % 5)) % len(r.manifest.ActiveCustomers)
			if dst == cIdx {
				dst = (cIdx + 1) % len(r.manifest.ActiveCustomers)
			}
			status, latMs, bookLabel, _, decCode, err = r.doTransfer(ctx, ord, cIdx, dst, 500, countStats)
		}
	case "card_auth":
		status, latMs, decCode, err = r.doCardAuth(ctx, cIdx, ord, countStats)
	case "card_capture":
		status, latMs, bookLabel, decCode, err = r.doCardCapture(ctx, ord, countStats)
	case "card_release":
		status, latMs, bookLabel, decCode, err = r.doCardRelease(ctx, ord, countStats)
	case "cash_op":
		status, latMs, decCode, err = r.doCashOp(ctx, ord, cIdx, countStats)
	case "external_peer":
		status, latMs, decCode, err = r.doExternalPeer(ctx, ord, cIdx, countStats)
	}

	if countStats {
		r.mu.Lock()
		r.cmdCounts[kind]++
		r.bookCounts[bookLabel]++
		r.langCounts[lang]++
		if err == nil && status > 0 {
			r.writesMs = append(r.writesMs, latMs)
			r.latByBook[bookLabel] = append(r.latByBook[bookLabel], latMs)
			r.latByLang[lang] = append(r.latByLang[lang], latMs)
		}
		if err != nil || status >= 500 {
			r.writeTechErrs.Add(1)
		} else if status >= 400 {
			r.bizDeclines.Add(1)
			if decCode == "" {
				decCode = fmt.Sprintf("HTTP_%d", status)
			}
			r.declines[decCode]++
		}
		r.mu.Unlock()
	}

	// Execute 2 read commands (position + entries) per SCALE.md §29.
	r.doAccountReads(ctx, cIdx, countStats)
}

func (r *Runner) doTransfer(ctx context.Context, ord, srcIdx, dstIdx int, amt int64, recordEffect bool) (int, float64, string, string, string, error) {
	src := r.manifest.ActiveCustomers[srcIdx]
	dst := r.manifest.ActiveCustomers[dstIdx]
	bookLabel := src.Book
	if src.Book != dst.Book {
		bookLabel = "CROSS_BOOK"
	}
	idem := fmt.Sprintf("%s-tx-%d", r.runTag, ord)
	payload, _ := json.Marshal(map[string]any{
		"clientInstructionId": idem,
		"debitAccountId":      src.AccountID,
		"creditAccountId":     dst.AccountID,
		"amount": map[string]string{
			"currency": "EGP",
			"piastres": strconv.FormatInt(amt, 10),
		},
	})
	tok, err := r.tokens.GetToken(src.Username, src.Password)
	if err != nil {
		return 0, 0, bookLabel, "", "", err
	}
	status, body, latMs, dec, err := r.postJSON(ctx, "/v1/transfers", tok, idem, payload)
	instID := ""
	if err == nil && status >= 200 && status < 300 {
		var resp struct {
			InstructionID string `json:"instructionId"`
		}
		_ = json.Unmarshal(body, &resp)
		instID = resp.InstructionID
		if recordEffect {
			r.writeEffect(EffectRecord{
				Kind:           "TRANSFER",
				IdempotencyKey: idem,
				InstructionID:  instID,
				AmountPiastres: strconv.FormatInt(amt, 10),
				Book:           bookLabel,
				Status:         status,
			})
		}
	}
	return status, latMs, bookLabel, instID, dec, err
}

func (r *Runner) doCardAuth(ctx context.Context, cIdx, ord int, recordEffect bool) (int, float64, string, error) {
	c := r.manifest.ActiveCustomers[cIdx]
	idem := fmt.Sprintf("%s-ca-%d", r.runTag, ord)
	amt := int64(400)
	payload, _ := json.Marshal(map[string]any{
		"cardId":         c.CardID,
		"authCode":       idem,
		"merchantRef":    "SIM-POS-01",
		"amountPiastres": amt,
	})
	tok, err := r.tokens.GetToken(c.Username, c.Password)
	if err != nil {
		return 0, 0, "", err
	}
	status, body, latMs, dec, err := r.postJSON(ctx, "/v1/cards/authorizations", tok, idem, payload)
	if err == nil && status >= 200 && status < 300 {
		var view struct {
			ID            string `json:"id"`
			InstructionID string `json:"instructionId"`
			Book          string `json:"book"`
		}
		if json.Unmarshal(body, &view) == nil && view.ID != "" {
			r.mu.Lock()
			if len(r.holds) < 4096 {
				r.holds = append(r.holds, activeHold{
					AuthID:    view.ID,
					CustIdx:   cIdx,
					Remaining: amt,
					Book:      view.Book,
				})
			}
			r.mu.Unlock()
			if recordEffect {
				r.writeEffect(EffectRecord{
					Kind:           "CARD_AUTH",
					IdempotencyKey: idem,
					InstructionID:  view.InstructionID,
					AuthID:         view.ID,
					AmountPiastres: strconv.FormatInt(amt, 10),
					Book:           c.Book,
					Status:         status,
				})
			}
		}
	}
	return status, latMs, dec, err
}

func (r *Runner) popHold() (activeHold, bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if len(r.holds) == 0 {
		return activeHold{}, false
	}
	h := r.holds[0]
	r.holds = r.holds[1:]
	return h, true
}

func (r *Runner) doCardCapture(ctx context.Context, ord int, recordEffect bool) (int, float64, string, string, error) {
	h, ok := r.popHold()
	if !ok {
		return r.doCardAuthAndImmediateOp(ctx, ord, recordEffect)
	}
	c := r.manifest.ActiveCustomers[h.CustIdx]
	idem := fmt.Sprintf("%s-cc-%d", r.runTag, ord)
	payload, _ := json.Marshal(map[string]any{
		"operationRef":     idem,
		"amountPiastres":   h.Remaining,
		"releaseRemainder": false,
	})
	tok, err := r.tokens.GetToken(c.Username, c.Password)
	if err != nil {
		return 0, 0, c.Book, "", err
	}
	status, body, latMs, dec, err := r.postJSON(ctx, "/v1/cards/authorizations/"+h.AuthID+"/captures", tok, idem, payload)
	if err == nil && status >= 200 && status < 300 && recordEffect {
		var res struct {
			OperationID string `json:"operationId"`
			JournalID   string `json:"journalId"`
		}
		_ = json.Unmarshal(body, &res)
		r.writeEffect(EffectRecord{
			Kind:           "CARD_CAPTURE",
			IdempotencyKey: idem,
			AuthID:         h.AuthID,
			OperationID:    res.OperationID,
			JournalID:      res.JournalID,
			AmountPiastres: strconv.FormatInt(h.Remaining, 10),
			Book:           c.Book,
			Status:         status,
		})
	}
	return status, latMs, c.Book, dec, err
}

func (r *Runner) doCardRelease(ctx context.Context, ord int, recordEffect bool) (int, float64, string, string, error) {
	h, ok := r.popHold()
	if !ok {
		cIdx := r.pickCustomerIdx(ord)
		st, lat, dec, err := r.doCardAuth(ctx, cIdx, ord, recordEffect)
		return st, lat, r.manifest.ActiveCustomers[cIdx].Book, dec, err
	}
	c := r.manifest.ActiveCustomers[h.CustIdx]
	idem := fmt.Sprintf("%s-cr-%d", r.runTag, ord)
	payload, _ := json.Marshal(map[string]any{
		"operationRef":   idem,
		"amountPiastres": h.Remaining,
	})
	tok, err := r.tokens.GetToken(c.Username, c.Password)
	if err != nil {
		return 0, 0, c.Book, "", err
	}
	status, body, latMs, dec, err := r.postJSON(ctx, "/v1/cards/authorizations/"+h.AuthID+"/releases", tok, idem, payload)
	if err == nil && status >= 200 && status < 300 && recordEffect {
		var res struct {
			OperationID string `json:"operationId"`
		}
		_ = json.Unmarshal(body, &res)
		r.writeEffect(EffectRecord{
			Kind:           "CARD_RELEASE",
			IdempotencyKey: idem,
			AuthID:         h.AuthID,
			OperationID:    res.OperationID,
			AmountPiastres: strconv.FormatInt(h.Remaining, 10),
			Book:           c.Book,
			Status:         status,
		})
	}
	return status, latMs, c.Book, dec, err
}

func (r *Runner) doCardAuthAndImmediateOp(ctx context.Context, ord int, recordEffect bool) (int, float64, string, string, error) {
	cIdx := r.pickCustomerIdx(ord)
	st, lat, dec, err := r.doCardAuth(ctx, cIdx, ord, recordEffect)
	return st, lat, r.manifest.ActiveCustomers[cIdx].Book, dec, err
}

func (r *Runner) doCashOp(ctx context.Context, ord, cIdx int, recordEffect bool) (int, float64, string, error) {
	c := r.manifest.ActiveCustomers[cIdx]
	tills := r.tillsByBook[c.Book]
	if len(tills) == 0 {
		tills = r.manifest.Tills
	}
	if len(tills) == 0 {
		return 400, 0, "NO_TILLS", nil
	}
	till := tills[ord%len(tills)]
	idem := fmt.Sprintf("%s-cash-%d", r.runTag, ord)
	amt := int64(250)
	subPath := "/deposits"
	opKind := "CASH_DEPOSIT"
	if ord%2 == 1 {
		subPath = "/withdrawals"
		opKind = "CASH_WITHDRAWAL"
	}
	payload, _ := json.Marshal(map[string]any{
		"clientInstructionId": idem,
		"accountReference":    c.AccountID,
		"amount": map[string]string{
			"currency": "EGP",
			"piastres": strconv.FormatInt(amt, 10),
		},
	})
	tok, err := r.tokens.GetToken(till.Username, till.Password)
	if err != nil {
		return 0, 0, "", err
	}
	status, body, latMs, dec, err := r.postJSON(ctx, "/v1/tills/"+till.TillID+subPath, tok, idem, payload)
	if err == nil && status >= 200 && status < 300 && recordEffect {
		var rcpt struct {
			InstructionID string `json:"instructionId"`
			JournalID     string `json:"journalId"`
		}
		_ = json.Unmarshal(body, &rcpt)
		r.writeEffect(EffectRecord{
			Kind:           opKind,
			IdempotencyKey: idem,
			InstructionID:  rcpt.InstructionID,
			JournalID:      rcpt.JournalID,
			AmountPiastres: strconv.FormatInt(amt, 10),
			Book:           till.Book,
			Status:         status,
		})
	}
	return status, latMs, dec, err
}

func (r *Runner) doExternalPeer(ctx context.Context, ord, cIdx int, recordEffect bool) (int, float64, string, error) {
	c := r.manifest.ActiveCustomers[cIdx]
	idem := fmt.Sprintf("%s-peer-%d", r.runTag, ord)
	amt := int64(300)
	payload, _ := json.Marshal(map[string]any{
		"sourceAccountId": c.AccountID,
		"rail":            "INSTANT",
		"adapter":         "SIM-IPN-01",
		"peerCode":        "SIM-PEER-01",
		"externalRef":     idem,
		"amountPiastres":  amt,
	})
	tok, err := r.tokens.GetToken(c.Username, c.Password)
	if err != nil {
		return 0, 0, "", err
	}
	status, body, latMs, dec, err := r.postJSON(ctx, "/v1/peers/outgoing", tok, idem, payload)
	if err == nil && status >= 200 && status < 300 && recordEffect {
		var view struct {
			InstructionID string `json:"instructionId"`
			ClearingJrn   string `json:"clearingJournalId"`
		}
		_ = json.Unmarshal(body, &view)
		r.writeEffect(EffectRecord{
			Kind:           "EXTERNAL_PEER",
			IdempotencyKey: idem,
			InstructionID:  view.InstructionID,
			JournalID:      view.ClearingJrn,
			AmountPiastres: strconv.FormatInt(amt, 10),
			Book:           c.Book,
			Status:         status,
		})
	}
	return status, latMs, dec, err
}

func (r *Runner) doAccountReads(ctx context.Context, cIdx int, countStats bool) {
	c := r.manifest.ActiveCustomers[cIdx]
	tok, err := r.tokens.GetToken(c.Username, c.Password)
	if err != nil {
		if countStats {
			r.readTechErrs.Add(2)
		}
		return
	}
	for _, path := range []string{
		"/v1/accounts/" + c.AccountID + "/position",
		"/v1/accounts/" + c.AccountID + "/entries?limit=20",
	} {
		st, latMs, err := r.getJSON(ctx, path, tok)
		if countStats {
			r.readsExec.Add(1)
			r.mu.Lock()
			if err == nil && st > 0 {
				r.readsMs = append(r.readsMs, latMs)
			}
			if err != nil || st >= 500 {
				r.readTechErrs.Add(1)
			}
			r.mu.Unlock()
		}
	}
}

func (r *Runner) postJSON(ctx context.Context, path, token, idem string, payload []byte) (int, []byte, float64, string, error) {
	urlStr := strings.TrimRight(r.cfg.BaseURL, "/") + path
	t0 := time.Now()
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, urlStr, bytes.NewReader(payload))
	if err != nil {
		return 0, nil, 0, "", err
	}
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Idempotency-Key", idem)
	resp, err := r.client.Do(req)
	latMs := time.Since(t0).Seconds() * 1000.0
	if err != nil {
		return 0, nil, latMs, "", err
	}
	defer resp.Body.Close()
	body, rErr := io.ReadAll(resp.Body)
	if rErr != nil {
		return 0, nil, latMs, "", rErr
	}
	decCode := ""
	if resp.StatusCode >= 400 && resp.StatusCode < 500 {
		var errBody struct {
			Code string `json:"code"`
		}
		if json.Unmarshal(body, &errBody) == nil && errBody.Code != "" {
			decCode = errBody.Code
		}
	}
	return resp.StatusCode, body, latMs, decCode, nil
}

func (r *Runner) getJSON(ctx context.Context, path, token string) (int, float64, error) {
	urlStr := strings.TrimRight(r.cfg.BaseURL, "/") + path
	t0 := time.Now()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, urlStr, nil)
	if err != nil {
		return 0, 0, err
	}
	req.Header.Set("Authorization", "Bearer "+token)
	resp, err := r.client.Do(req)
	latMs := time.Since(t0).Seconds() * 1000.0
	if err != nil {
		return 0, latMs, err
	}
	_, _ = io.Copy(io.Discard, resp.Body)
	_ = resp.Body.Close()
	return resp.StatusCode, latMs, nil
}

func (r *Runner) writeEffect(rec EffectRecord) {
	if r.effectsWriter == nil {
		return
	}
	line, err := json.Marshal(rec)
	if err != nil {
		return
	}
	r.mu.Lock()
	_, _ = r.effectsWriter.Write(line)
	_ = r.effectsWriter.WriteByte('\n')
	r.mu.Unlock()
}

func (r *Runner) runHotspotContention(ctx context.Context) HotspotSummary {
	summary := HotspotSummary{Enabled: true}
	const raceWorkers = 16
	srcIdx := len(r.manifest.ActiveCustomers) - 1
	dstIdx := 0
	var wg sync.WaitGroup
	var okCnt, declCnt, techCnt atomic.Int64
	// Read current balance and contend simultaneously with chunks exceeding remaining balance on the second half.
	for i := 0; i < raceWorkers; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			ord := int(r.seq.Add(1))
			// Deliberately high amount (250,000 piastres = 2,500 EGP) vs 10,000 EGP balance -> at most 4 win, >=12 decline with 422!
			st, _, _, _, _, err := r.doTransfer(ctx, ord, srcIdx, dstIdx, 250_000, true)
			if err != nil || st >= 500 {
				techCnt.Add(1)
			} else if st >= 200 && st < 300 {
				okCnt.Add(1)
			} else if st >= 400 {
				declCnt.Add(1)
			}
		}(i)
	}
	wg.Wait()
	summary.RaceAttempts = raceWorkers
	summary.RaceSucceeded = int(okCnt.Load())
	summary.RaceBusinessDecline = int(declCnt.Load())
	summary.RaceTechnicalErrors = int(techCnt.Load())
	return summary
}

func (r *Runner) runSaturationSuite(ctx context.Context) ([]SaturationStepResult, float64, float64, int) {
	steps := make([]SaturationStepResult, 0, r.cfg.SaturationSteps)
	stepRate := r.cfg.Rate * 1.25
	var lastPass, firstFail float64
	stepDur := 6 * time.Second

	for s := 1; s <= r.cfg.SaturationSteps; s++ {
		beforeDispatched := r.dispatched.Load()
		beforeTech := r.writeTechErrs.Load() + r.readTechErrs.Load()
		r.mu.Lock()
		wIdxBefore := len(r.writesMs)
		r.mu.Unlock()

		t0 := time.Now()
		_ = r.runOpenLoopWindow(ctx, stepRate, stepDur, nil, true)
		el := time.Since(t0).Seconds()

		afterDispatched := r.dispatched.Load()
		afterTech := r.writeTechErrs.Load() + r.readTechErrs.Load()
		r.mu.Lock()
		stepWrites := append([]float64(nil), r.writesMs[wIdxBefore:]...)
		r.mu.Unlock()

		cnt := int(afterDispatched - beforeDispatched)
		errs := int(afterTech - beforeTech)
		errRate := 0.0
		if cnt > 0 {
			errRate = float64(errs) / float64(cnt*3)
		}
		wStats := ComputeLatencyStats(stepWrites)
		passed := errs == 0 || (errRate <= 0.001 && wStats.P99Ms <= 2000.0)
		steps = append(steps, SaturationStepResult{
			Step:               s,
			TargetRate:         round2(stepRate),
			AchievedRate:       round2(float64(cnt) / max(el, 0.001)),
			Scheduled:          cnt,
			TechnicalErrors:    errs,
			TechnicalErrorRate: errRate,
			P99Ms:              wStats.P99Ms,
			Passed:             passed,
		})
		if passed {
			lastPass = round2(stepRate)
		} else if firstFail == 0 {
			firstFail = round2(stepRate)
		}
		stepRate *= 1.25
	}

	recDur := r.cfg.RecoveryDuration
	if recDur <= 0 {
		recDur = 5 * time.Second
	}
	beforeRec := r.writeTechErrs.Load() + r.readTechErrs.Load()
	_ = r.runOpenLoopWindow(ctx, r.cfg.Rate, recDur, nil, true)
	recErrs := int((r.writeTechErrs.Load() + r.readTechErrs.Load()) - beforeRec)
	return steps, lastPass, firstFail, recErrs
}

func (r *Runner) runCommitTimeoutDrill(ctx context.Context) FaultDrillSummary {
	fp, err := faultproxy.Start(r.cfg.BaseURL, "/v1/transfers", 1)
	if err != nil {
		return FaultDrillSummary{Executed: true}
	}
	defer fp.Close()

	origBase := r.cfg.BaseURL
	r.cfg.BaseURL = fp.URL
	defer func() { r.cfg.BaseURL = origBase }()

	ord := int(r.seq.Add(1))
	c0 := r.manifest.ActiveCustomers[0]
	c1 := r.manifest.ActiveCustomers[1]
	idem := fmt.Sprintf("%s-fault-drop-%d", r.runTag, ord)
	payload, _ := json.Marshal(map[string]any{
		"clientInstructionId": idem,
		"debitAccountId":      c0.AccountID,
		"creditAccountId":     c1.AccountID,
		"amount": map[string]string{
			"currency": "EGP",
			"piastres": "750",
		},
	})
	tok, err := r.tokens.GetToken(c0.Username, c0.Password)
	if err != nil {
		return FaultDrillSummary{Executed: true}
	}

	firstDropErrs := 0
	_, _, _, _, err1 := r.postJSON(ctx, "/v1/transfers", tok, idem, payload)
	if err1 != nil {
		firstDropErrs++
	}

	st2, body2, _, _, err2 := r.postJSON(ctx, "/v1/transfers", tok, idem, payload)
	instID := ""
	dupOK := false
	if err2 == nil && (st2 == 200 || st2 == 201) {
		var resp struct {
			InstructionID string `json:"instructionId"`
			State         string `json:"state"`
		}
		if json.Unmarshal(body2, &resp) == nil && resp.InstructionID != "" {
			instID = resp.InstructionID
			dupOK = true
			r.writeEffect(EffectRecord{
				Kind:           "TRANSFER",
				IdempotencyKey: idem,
				InstructionID:  instID,
				AmountPiastres: "750",
				Book:           c0.Book,
				Status:         st2,
			})
		}
	}

	return FaultDrillSummary{
		Executed:               true,
		DropsInjected:          fp.InjectedDrops.Load(),
		FirstAttemptDropErrs:   firstDropErrs,
		RetriedInstructionID:   instID,
		DuplicateEffectCheckOK: dupOK && firstDropErrs == 1 && fp.InjectedDrops.Load() == 1,
	}
}

func copyMapInt(src map[string]int) map[string]int {
	dst := make(map[string]int, len(src))
	for k, v := range src {
		dst[k] = v
	}
	return dst
}

// RandomCustomerPair returns two distinct active indices for test helpers.
func RandomCustomerPair(n int) (int, int) {
	if n < 2 {
		return 0, 0
	}
	a := rand.IntN(n)
	b := (a + 1 + rand.IntN(n-1)) % n
	return a, b
}
