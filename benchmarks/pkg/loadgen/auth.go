package loadgen

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

type tokenEntry struct {
	mu        sync.Mutex
	token     string
	expiresAt time.Time
}

// TokenPool obtains and refreshes real RS256 OIDC JWTs from Keycloak for synthetic actors.
type TokenProvider struct {
	tokenEndpoint string
	clientID      string
	httpClient    *http.Client
	mu            sync.RWMutex
	entries       map[string]*tokenEntry
}

func NewTokenProvider(issuer string) *TokenProvider {
	clean := strings.TrimRight(issuer, "/")
	return &TokenProvider{
		tokenEndpoint: clean + "/protocol/openid-connect/token",
		clientID:      "bank-web",
		httpClient: &http.Client{
			Timeout: 15 * time.Second,
			Transport: &http.Transport{
				MaxIdleConns:        128,
				MaxIdleConnsPerHost: 128,
				IdleConnTimeout:     60 * time.Second,
			},
		},
		entries: make(map[string]*tokenEntry),
	}
}

func (tp *TokenProvider) GetToken(username, password string) (string, error) {
	tp.mu.RLock()
	entry := tp.entries[username]
	tp.mu.RUnlock()
	if entry == nil {
		tp.mu.Lock()
		entry = tp.entries[username]
		if entry == nil {
			entry = &tokenEntry{}
			tp.entries[username] = entry
		}
		tp.mu.Unlock()
	}

	entry.mu.Lock()
	defer entry.mu.Unlock()
	if entry.token != "" && time.Now().Add(45*time.Second).Before(entry.expiresAt) {
		return entry.token, nil
	}

	form := url.Values{}
	form.Set("grant_type", "password")
	form.Set("client_id", tp.clientID)
	form.Set("username", username)
	form.Set("password", password)
	form.Set("scope", "openid profile")

	req, err := http.NewRequest(http.MethodPost, tp.tokenEndpoint, strings.NewReader(form.Encode()))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")

	resp, err := tp.httpClient.Do(req)
	if err != nil {
		return "", fmt.Errorf("oidc token request failed for %s: %w", username, err)
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(resp.Body)
	if resp.StatusCode != http.StatusOK {
		return "", fmt.Errorf("oidc token HTTP %d for %s: %s", resp.StatusCode, username, string(body))
	}

	var parsed struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   int    `json:"expires_in"`
	}
	if err := json.Unmarshal(body, &parsed); err != nil || parsed.AccessToken == "" {
		return "", fmt.Errorf("invalid token response for %s", username)
	}
	ttl := time.Duration(parsed.ExpiresIn) * time.Second
	if ttl < 60*time.Second {
		ttl = 60 * time.Second
	}
	entry.token = parsed.AccessToken
	entry.expiresAt = time.Now().Add(ttl)
	return entry.token, nil
}
