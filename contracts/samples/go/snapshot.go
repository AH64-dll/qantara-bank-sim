package main

import (
	v1 "bank/contracts/generated/go"
	"crypto/ed25519"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"os"
)

// Check the actual generated Go wire model against a Node-signed snapshot.
func checkSnapshot() {
	must := func(err error) {
		if err != nil {
			panic(err)
		}
	}
	raw, err := os.ReadFile("build/signed-close.json")
	must(err)
	var snapshot v1.CloseSnapshot
	must(json.Unmarshal(raw, &snapshot))
	encoded, err := json.Marshal(snapshot)
	must(err)
	var fields map[string]any
	must(json.Unmarshal(encoded, &fields))
	delete(fields, "signature")
	sig, err := base64.RawURLEncoding.DecodeString(snapshot.Signature)
	must(err)
	der, err := os.ReadFile("build/close-public.der")
	must(err)
	key, err := x509.ParsePKIXPublicKey(der)
	must(err)
	valid := func() bool {
		message, err := json.Marshal(fields)
		must(err)
		return ed25519.Verify(key.(ed25519.PublicKey), message, sig)
	}
	if !valid() {
		panic("invalid close signature")
	}
	fields["periodId"] = "altered"
	if valid() {
		panic("accepted altered close")
	}
}
