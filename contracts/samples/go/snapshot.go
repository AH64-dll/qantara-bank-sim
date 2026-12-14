package main

import (
	"crypto/ed25519"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"os"
	"reflect"
	"regexp"

	v1 "bank/contracts/generated/go"
)

type closeContext struct {
	Header map[string]any
	Books  []string
}

var totalAmount = regexp.MustCompile(`^(0|[1-9][0-9]*)$`)

func acceptsClose(raw json.RawMessage, trusted closeContext, key ed25519.PublicKey) bool {
	var snapshot v1.CloseSnapshot
	if json.Unmarshal(raw, &snapshot) != nil || !exact(vector{Data: raw}, snapshot) {
		return false
	}
	sig, err := base64.RawURLEncoding.Strict().DecodeString(snapshot.Signature)
	if err != nil || len(sig) != ed25519.SignatureSize || base64.RawURLEncoding.EncodeToString(sig) != snapshot.Signature {
		return false
	}
	if len(trusted.Books) == 0 || len(snapshot.Totals) != len(trusted.Books) {
		return false
	}
	for i, row := range snapshot.Totals {
		if row.Book != trusted.Books[i] || row.Currency != "EGP" || !totalAmount.MatchString(row.GrossDebitsPiastres) || row.GrossDebitsPiastres != row.GrossCreditsPiastres {
			return false
		}
	}
	// JSON maps sort keys recursively. Only revision is numeric (int32).
	var fields map[string]any
	if json.Unmarshal(raw, &fields) != nil {
		return false
	}
	delete(fields, "signature")
	message, err := json.Marshal(fields)
	delete(fields, "totals")
	return err == nil && reflect.DeepEqual(fields, trusted.Header) && ed25519.Verify(key, message, sig)
}

func checkSnapshot() {
	must := func(err error) {
		if err != nil {
			panic(err)
		}
	}
	der, err := os.ReadFile("build/close-public.der")
	must(err)
	key, err := x509.ParsePKIXPublicKey(der)
	must(err)
	raw, err := os.ReadFile("build/close-vectors.json")
	must(err)
	var tests []struct {
		Data    json.RawMessage
		Context closeContext
	}
	must(json.Unmarshal(raw, &tests))
	results := make([]bool, len(tests))
	for i, test := range tests {
		results[i] = acceptsClose(test.Data, test.Context, key.(ed25519.PublicKey))
	}
	output, err := json.Marshal(results)
	must(err)
	must(os.WriteFile("build/close-go.json", output, 0600))
}
