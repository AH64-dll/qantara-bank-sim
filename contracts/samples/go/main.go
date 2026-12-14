package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"math"
	"os"
	"reflect"
	"regexp"
	"strconv"
	"strings"
	"time"

	v1 "bank/contracts/generated/go"
)

type vector struct {
	Kind string
	Data json.RawMessage
}

var identifier = regexp.MustCompile(`^[A-Za-z0-9._:-]{1,128}$`)
var fieldPath = regexp.MustCompile(`^[A-Za-z0-9._:\[\]-]{1,128}$`)

func ids(values ...string) bool {
	for _, value := range values {
		if !identifier.MatchString(value) {
			return false
		}
	}
	return true
}

// Compare decoded JSON objects without depending on key order. Struct decoding
// alone ignores case in property names and treats null scalars as zero values.
func exact(test vector, value any) bool {
	data, err := json.Marshal(value)
	if err != nil {
		return false
	}
	var input, output any
	return json.Unmarshal(test.Data, &input) == nil && json.Unmarshal(data, &output) == nil && reflect.DeepEqual(input, output)
}

func decode(test vector) any {
	decoder := json.NewDecoder(bytes.NewReader(test.Data))
	decoder.DisallowUnknownFields()
	switch test.Kind {
	case "payroll":
		var req v1.PayrollRequest
		if decoder.Decode(&req) != nil || len(req.Items) == 0 || !ids(req.DebitAccountId, req.ClientInstructionId) || !exact(test, req) {
			return nil
		}
		var total int64
		seen := make(map[string]bool)
		for _, item := range req.Items {
			raw := item.Amount.Piastres
			amount, err := strconv.ParseInt(raw, 10, 64)
			if err != nil || amount <= 0 || raw != strconv.FormatInt(amount, 10) || item.Amount.Currency != "EGP" ||
				!ids(item.ItemId, item.CreditAccountId) || seen[item.ItemId] || amount > math.MaxInt64-total {
				return nil
			}
			total += amount
			seen[item.ItemId] = true
		}
		return req
	case "event":
		var event v1.PaymentPosted
		if decoder.Decode(&event) != nil || event.Type != "payment.posted.v1" || event.Version < 1 ||
			event.Version > math.MaxInt32 || !exact(test, event) ||
			!ids(event.EventId, event.SimulationId, event.AggregateId, event.CorrelationId, event.PostingId) || !strings.HasSuffix(event.OccurredAt, "Z") {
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
		if decoder.Decode(&resp) != nil || resp.Revision < 1 || !ids(resp.InstructionId) || resp.Revision > math.MaxInt32 || !exact(test, resp) {
			return nil
		}
		switch resp.State {
		case "PENDING_APPROVAL", "REJECTED", "POSTED", "CANCELLED", "PARTIAL":
			return resp
		default:
			return nil
		}
	case "identity-scope":
		var scope v1.IdentityScope
		if decoder.Decode(&scope) != nil || !ids(scope.SimulationId, scope.ActorId, scope.PrincipalId) || !exact(test, scope) {
			return nil
		}
		return scope
	case "error":
		var issue v1.ApiError
		if decoder.Decode(&issue) != nil || !ids(issue.Code, issue.CorrelationId) || issue.Fields == nil || !exact(test, issue) {
			return nil
		}
		for _, field := range issue.Fields {
			if !fieldPath.MatchString(field) {
				return nil
			}
		}
		return issue
	default:
		panic(errors.New("unrecognized fixture"))
	}
}

func main() {
	checkSnapshot()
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
