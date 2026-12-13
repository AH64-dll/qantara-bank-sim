package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"math"
	"os"
	"strconv"
	"strings"
	"time"

	v1 "bank/contracts/generated/go"
)

type vector struct {
	Kind string
	Data json.RawMessage
}

func decode(test vector) any {
	decoder := json.NewDecoder(bytes.NewReader(test.Data))
	decoder.DisallowUnknownFields()
	switch test.Kind {
	case "payroll":
		var req v1.PayrollRequest
		if decoder.Decode(&req) != nil || len(req.Items) == 0 || req.DebitAccountId == "" || req.ClientInstructionId == "" {
			return nil
		}
		var total int64
		seen := make(map[string]bool)
		for _, item := range req.Items {
			raw := item.Amount.Piastres
			amount, err := strconv.ParseInt(raw, 10, 64)
			if err != nil || amount <= 0 || raw != strconv.FormatInt(amount, 10) || item.Amount.Currency != "EGP" ||
				item.ItemId == "" || item.CreditAccountId == "" || seen[item.ItemId] || amount > math.MaxInt64-total {
				return nil
			}
			total += amount
			seen[item.ItemId] = true
		}
		return req
	case "event":
		var event v1.PaymentPosted
		if decoder.Decode(&event) != nil || event.Type != "payment.posted.v1" || event.Version < 1 ||
			event.Version > math.MaxInt32 || !strings.HasSuffix(event.OccurredAt, "Z") {
			return nil
		}
		if _, err := time.Parse(time.DateOnly, event.BusinessDate); err != nil {
			return nil
		}
		if _, err := time.Parse(time.RFC3339Nano, event.OccurredAt); err != nil {
			return nil
		}
		return event
	case "response":
		var resp v1.PayrollResponse
		if decoder.Decode(&resp) != nil || resp.Revision < 1 || resp.InstructionId == "" {
			return nil
		}
		return resp
	default:
		panic(errors.New("unrecognized fixture"))
	}
}

func main() {
	data, err := os.ReadFile("build/vectors.json")
	if err != nil {
		panic(err)
	}
	var tests []vector
	if err = json.Unmarshal(data, &tests); err != nil {
		panic(err)
	}
	results := make([]any, len(tests))
	for i, test := range tests {
		results[i] = decode(test)
	}
	if err = json.NewEncoder(os.Stdout).Encode(results); err != nil {
		panic(err)
	}
}
