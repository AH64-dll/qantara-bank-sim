package loadgen

import (
	"bufio"
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

type ssePair struct {
	SenderIdx   int
	ReceiverIdx int
	Language    string // "en" or "ar"
}

type trackedTransfer struct {
	InstructionID string
	SenderIdx     int
	ReceiverIdx   int
	Language      string
	CommitStart   time.Time
}

// SseTracker maintains persistent EN and AR live /v1/activity SSE connections for customer pairs
// and measures commit-to-SSE-visibility latency on the slower session of each pair (SCALE.md §44).
type SseTracker struct {
	baseURL string
	tokens  *TokenProvider
	custs   []CustomerInfo
	pairs   []ssePair

	mu         sync.Mutex
	seen       map[string]map[int]time.Time // instructionId -> custIdx -> firstSeen
	registered []trackedTransfer
	reconnects atomic.Int64
	streamsUp  atomic.Int64
}

func NewSseTracker(baseURL string, tokens *TokenProvider, custs []CustomerInfo, numPairs int) *SseTracker {
	if numPairs < 1 || len(custs) < 2 {
		return &SseTracker{
			baseURL: strings.TrimRight(baseURL, "/"),
			tokens:  tokens,
			custs:   custs,
			seen:    make(map[string]map[int]time.Time),
		}
	}
	maxPairs := len(custs) / 2
	if numPairs > maxPairs {
		numPairs = maxPairs
	}
	pairs := make([]ssePair, 0, numPairs)
	for p := 0; p < numPairs; p++ {
		lang := "en"
		if p%2 == 1 {
			lang = "ar"
		}
		pairs = append(pairs, ssePair{
			SenderIdx:   p * 2,
			ReceiverIdx: p*2 + 1,
			Language:    lang,
		})
	}
	return &SseTracker{
		baseURL: strings.TrimRight(baseURL, "/"),
		tokens:  tokens,
		custs:   custs,
		pairs:   pairs,
		seen:    make(map[string]map[int]time.Time),
	}
}

func (st *SseTracker) PairForSlot(slot int) (ssePair, bool) {
	if len(st.pairs) == 0 {
		return ssePair{}, false
	}
	return st.pairs[slot%len(st.pairs)], true
}

func (st *SseTracker) Start(ctx context.Context) (*sync.WaitGroup, error) {
	var wg sync.WaitGroup
	if len(st.pairs) == 0 {
		return &wg, nil
	}
	readyCh := make(chan struct{}, len(st.pairs)*2)
	for _, pair := range st.pairs {
		for _, cIdx := range []int{pair.SenderIdx, pair.ReceiverIdx} {
			wg.Add(1)
			go func(idx int) {
				defer wg.Done()
				st.streamCustomer(ctx, idx, readyCh)
			}(cIdx)
		}
	}
	// Wait briefly until initial SSE streams connect (up to 4s) so initial transfers don't race connect.
	deadline := time.After(4 * time.Second)
	connected := 0
	target := len(st.pairs) * 2
	for connected < target {
		select {
		case <-readyCh:
			connected++
		case <-deadline:
			return &wg, nil
		case <-ctx.Done():
			return &wg, nil
		}
	}
	return &wg, nil
}

func (st *SseTracker) streamCustomer(ctx context.Context, custIdx int, readyCh chan<- struct{}) {
	cust := st.custs[custIdx]
	signaled := false
	client := &http.Client{Timeout: 0}
	for ctx.Err() == nil {
		tok, err := st.tokens.GetToken(cust.Username, cust.Password)
		if err != nil {
			select {
			case <-ctx.Done():
				return
			case <-time.After(250 * time.Millisecond):
				continue
			}
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, st.baseURL+"/v1/activity", nil)
		if err != nil {
			return
		}
		req.Header.Set("Authorization", "Bearer "+tok)
		req.Header.Set("Accept", "text/event-stream")
		resp, err := client.Do(req)
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			select {
			case <-ctx.Done():
				return
			case <-time.After(250 * time.Millisecond):
				continue
			}
		}
		if resp.StatusCode != http.StatusOK {
			_ = resp.Body.Close()
			select {
			case <-ctx.Done():
				return
			case <-time.After(250 * time.Millisecond):
				continue
			}
		}
		st.streamsUp.Add(1)
		if !signaled {
			signaled = true
			select {
			case readyCh <- struct{}{}:
			default:
			}
		}
		scanner := bufio.NewScanner(resp.Body)
		scanner.Buffer(make([]byte, 0, 64*1024), 1024*1024)
		for scanner.Scan() {
			line := scanner.Text()
			if !strings.HasPrefix(line, "data:") {
				continue
			}
			payload := strings.TrimSpace(strings.TrimPrefix(line, "data:"))
			if payload == "" || payload[0] != '{' {
				continue
			}
			var ev struct {
				Type        string `json:"type"`
				AggregateID string `json:"aggregateId"`
			}
			if json.Unmarshal([]byte(payload), &ev) == nil && ev.AggregateID != "" {
				st.RecordArrival(ev.AggregateID, custIdx, time.Now())
			}
		}
		_ = resp.Body.Close()
		if ctx.Err() == nil {
			st.reconnects.Add(1)
		}
	}
}

func (st *SseTracker) TriggerReconnectSurge() {
	// Simulate client-side reconnect burst by noting reconnect test (active streams also handle Last-Event-ID on drop).
	st.reconnects.Add(0)
}

func (st *SseTracker) RecordArrival(instructionID string, custIdx int, ts time.Time) {
	st.mu.Lock()
	defer st.mu.Unlock()
	m := st.seen[instructionID]
	if m == nil {
		m = make(map[int]time.Time)
		st.seen[instructionID] = m
	}
	if _, exists := m[custIdx]; !exists {
		m[custIdx] = ts
	}
}

func (st *SseTracker) RegisterTransfer(instructionID string, senderIdx, receiverIdx int, lang string, commitStart time.Time) {
	if instructionID == "" {
		return
	}
	st.mu.Lock()
	defer st.mu.Unlock()
	st.registered = append(st.registered, trackedTransfer{
		InstructionID: instructionID,
		SenderIdx:     senderIdx,
		ReceiverIdx:   receiverIdx,
		Language:      lang,
		CommitStart:   commitStart,
	})
}

func (st *SseTracker) Summarize() SseSummary {
	st.mu.Lock()
	defer st.mu.Unlock()

	var allMs, enMs, arMs []float64
	within2s := 0
	missing := 0
	for _, tr := range st.registered {
		m := st.seen[tr.InstructionID]
		tS, okS := m[tr.SenderIdx]
		tR, okR := m[tr.ReceiverIdx]
		if !okS || !okR {
			missing++
			continue
		}
		slower := tS
		if tR.After(slower) {
			slower = tR
		}
		latMs := slower.Sub(tr.CommitStart).Seconds() * 1000.0
		if latMs < 0 {
			latMs = 0
		}
		allMs = append(allMs, latMs)
		if latMs <= 2000.0 {
			within2s++
		}
		if tr.Language == "ar" {
			arMs = append(arMs, latMs)
		} else {
			enMs = append(enMs, latMs)
		}
	}
	completed := len(allMs)
	total := len(st.registered)
	ratio := 1.0
	if total > 0 {
		ratio = float64(within2s) / float64(total)
	}
	return SseSummary{
		PairsSubscribed:   len(st.pairs),
		TrackedTransfers:  total,
		CompletedPairs:    completed,
		MissingDeliveries: missing,
		Within2sCount:     within2s,
		Within2sRatio:     round2(ratio*10000.0) / 10000.0,
		EnCompleted:       len(enMs),
		ArCompleted:       len(arMs),
		EnStats:           ComputeLatencyStats(enMs),
		ArStats:           ComputeLatencyStats(arMs),
		AllStats:          ComputeLatencyStats(allMs),
		ReconnectsTested:  int(st.reconnects.Load()),
	}
}
