// Package day connects the two-branch simulation plan to the loopback bank.
// It never contacts an external payment or identity service.
package day

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"

	v1 "bank/contracts/generated/go"
	"bank/simulation/generator"
)

type Seed struct {
	RunID, PeriodID, BusinessDate, TillAID, TillBID, OpeningSHA256, ManifestSHA256, Policy string
	Actors                                                                                 map[string]string
}
type Login struct{ Username, Password string }
type Client struct {
	plan   []generator.Command
	seed   Seed
	origin string
	http   *http.Client
	tokens map[string]string
	key    ed25519.PublicKey
}

var uuid = regexp.MustCompile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

func local(raw, path string) bool {
	u, err := url.Parse(raw)
	return err == nil && u.Scheme == "http" && u.Hostname() == "127.0.0.1" && u.Port() != "" && u.User == nil && u.Path == path && raw == "http://"+u.Host+path
}

// Connect checks both fixture digests and every identity before the first write.
func Connect(ctx context.Context, origin, issuer string, seed Seed, users map[string]Login, manifest, opening, der []byte) (*Client, error) {
	if !local(origin, "") || !local(issuer, "/realms/bank-sim") {
		return nil, errors.New("loopback simulation endpoints required")
	}
	if seed.Policy != "ORG-1" || !uuid.MatchString(seed.RunID) || !uuid.MatchString(seed.PeriodID) || !uuid.MatchString(seed.TillAID) || !uuid.MatchString(seed.TillBID) || seed.TillAID == seed.TillBID ||
		fmt.Sprintf("%x", sha256.Sum256(manifest)) != seed.ManifestSHA256 || fmt.Sprintf("%x", sha256.Sum256(opening)) != seed.OpeningSHA256 {
		return nil, errors.New("invalid seed binding")
	}
	plan, err := generator.Generate(manifest, opening, generator.Options{RunID: seed.RunID})
	if err != nil {
		return nil, err
	}
	if plan.Scenario != "two-branch-payroll-v1" || len(plan.Commands) != 7 {
		return nil, errors.New("unsupported day plan")
	}
	for i, step := range []string{"opening", "deposit", "submit", "denySelf", "approve", "withdraw", "close"} {
		if plan.Commands[i].Step != step || plan.Commands[i].BusinessDate != seed.BusinessDate {
			return nil, errors.New("unexpected day schedule")
		}
	}
	pub, err := x509.ParsePKIXPublicKey(der)
	if err != nil {
		return nil, err
	}
	key, ok := pub.(ed25519.PublicKey)
	if !ok {
		return nil, errors.New("expected Ed25519 close signer")
	}
	c := &Client{plan: plan.Commands, seed: seed, origin: origin, key: key, tokens: map[string]string{}, http: &http.Client{
		Transport: &http.Transport{Proxy: nil}, Timeout: 15 * time.Second,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}}
	for role, client := range map[string]string{"preparer1": "bank-web", "signatory": "bank-web", "employee1": "bank-web", "tellerA": "bank-ops", "tellerB": "bank-ops", "reviewer": "bank-audit"} {
		login := users[role]
		if login.Username == "" || login.Password == "" || !uuid.MatchString(seed.Actors[role]) {
			return nil, fmt.Errorf("missing %s identity", role)
		}
		form := url.Values{"grant_type": {"password"}, "client_id": {client}, "username": {login.Username}, "password": {login.Password}}
		req, err := http.NewRequestWithContext(ctx, "POST", issuer+"/protocol/openid-connect/token", strings.NewReader(form.Encode()))
		if err != nil {
			return nil, err
		}
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		var token struct {
			Access string `json:"access_token"`
		}
		if err = c.send(req, 200, &token); err != nil {
			return nil, fmt.Errorf("login %s: %w", role, err)
		}
		if token.Access == "" {
			return nil, errors.New("empty access token")
		}
		c.tokens[role] = token.Access
		var me struct {
			SimulationID, ActorID, Policy string
			Simulation                    bool
		}
		if err = c.call(ctx, role, "/auth/me", "", nil, 200, &me); err != nil {
			return nil, err
		}
		if !me.Simulation || me.SimulationID != seed.RunID || me.ActorID != seed.Actors[role] || me.Policy != seed.Policy {
			return nil, fmt.Errorf("unexpected %s identity scope", role)
		}
	}
	return c, nil
}

func (c *Client) send(req *http.Request, expected int, out any) error {
	res, err := c.http.Do(req)
	if err != nil {
		return err
	}
	defer res.Body.Close()
	data, err := io.ReadAll(io.LimitReader(res.Body, 1<<20))
	if err != nil {
		return err
	}
	if res.StatusCode != expected {
		var failure v1.ApiError
		_ = json.Unmarshal(data, &failure)
		return fmt.Errorf("%s %s: HTTP %d (%s), expected %d", req.Method, req.URL.Path, res.StatusCode, failure.Code, expected)
	}
	return json.Unmarshal(data, out)
}
func (c *Client) call(ctx context.Context, role, path, key string, body any, status int, out any) error {
	method := "GET"
	var payload io.Reader
	if body != nil {
		if key == "" {
			return errors.New("missing command key")
		}
		method = "POST"
		data, err := json.Marshal(body)
		if err != nil {
			return err
		}
		payload = bytes.NewReader(data)
	}
	req, err := http.NewRequestWithContext(ctx, method, c.origin+path, payload)
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+c.tokens[role])
	if payload != nil {
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Idempotency-Key", key)
	}
	return c.send(req, status, out)
}

var piastres = regexp.MustCompile("^(0|[1-9][0-9]*)$")
var digest = regexp.MustCompile("^[0-9a-f]{64}$")

func (c *Client) verify(snapshot v1.CloseSnapshot) error {
	if snapshot.SimulationId != c.seed.RunID || snapshot.PeriodId != c.seed.PeriodID || snapshot.BusinessDate != c.seed.BusinessDate || snapshot.Policy != c.seed.Policy || !digest.MatchString(snapshot.SourceDigest) || snapshot.Revision < 1 || len(snapshot.Totals) != 2 {
		return errors.New("unexpected close snapshot scope")
	}
	for i, book := range []string{"CONV", "ISL"} {
		t := snapshot.Totals[i]
		if t.Book != book || t.Currency != "EGP" || !piastres.MatchString(t.GrossDebitsPiastres) || t.GrossDebitsPiastres != t.GrossCreditsPiastres {
			return errors.New("unbalanced or missing book")
		}
	}
	sig, err := base64.RawURLEncoding.Strict().DecodeString(snapshot.Signature)
	if err != nil {
		return err
	}
	raw, err := json.Marshal(snapshot)
	if err != nil {
		return err
	}
	var fields map[string]any
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	if err = dec.Decode(&fields); err != nil {
		return err
	}
	delete(fields, "signature")
	canonical, err := json.Marshal(fields)
	if err != nil {
		return err
	}
	if base64.RawURLEncoding.EncodeToString(sig) != snapshot.Signature || !ed25519.Verify(c.key, canonical, sig) {
		return errors.New("invalid close signature")
	}
	return nil
}
