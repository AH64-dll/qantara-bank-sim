package generator

import (
	"bytes"
	"encoding/json"
	"fmt"
	"reflect"
	"strings"
	"unicode/utf8"
)

// ParseCheckpoint validates the wire representation before Resume checks the
// digest and regenerates the prefix. Exactly one representation per field.
func ParseCheckpoint(raw []byte) (Checkpoint, error) {
	var cp Checkpoint
	if err := decodeStrictJSON(raw, &cp); err != nil {
		return Checkpoint{}, err
	}
	return cp, nil
}

func decodeStrictJSON(raw []byte, dst any) error {
	if !utf8.Valid(raw) {
		return fmt.Errorf("invalid UTF-8")
	}
	// Unmarshal checks scalar types, ranges, syntax and trailing data, but
	// folds key case, merges duplicates and truncates fixed-size arrays.
	if err := json.Unmarshal(raw, dst); err != nil {
		return err
	}
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.UseNumber()
	return checkShape(dec, reflect.TypeOf(dst).Elem())
}

// These inputs use explicit JSON tags, string-keyed maps and no embedded
// fields. Follow the declared types so a map key remains case sensitive.
func checkShape(dec *json.Decoder, typ reflect.Type) error {
	tok, err := dec.Token()
	if err != nil {
		return err
	}
	if tok == nil {
		return fmt.Errorf("unexpected null for %s", typ)
	}
	if typ.Kind() == reflect.Pointer {
		typ = typ.Elem()
	}
	switch tok {
	case json.Delim('{'):
		seen := make(map[string]bool)
		fields := make(map[string]reflect.Type)
		if typ.Kind() == reflect.Struct {
			for i := 0; i < typ.NumField(); i++ {
				f := typ.Field(i)
				name, _, _ := strings.Cut(f.Tag.Get("json"), ",")
				fields[name] = f.Type
			}
		}
		for dec.More() {
			key, err := dec.Token()
			if err != nil {
				return err
			}
			name := key.(string)
			if seen[name] {
				return fmt.Errorf("duplicate field %q", name)
			}
			seen[name] = true
			child := fields[name]
			if typ.Kind() == reflect.Map {
				child = typ.Elem()
			}
			if child == nil {
				return fmt.Errorf("unknown field %q", name)
			}
			if err := checkShape(dec, child); err != nil {
				return err
			}
		}
		if (typ == reflect.TypeFor[Checkpoint]() || typ == reflect.TypeFor[PRNGState]()) && len(seen) != len(fields) {
			return fmt.Errorf("missing field in %s", typ)
		}
	case json.Delim('['):
		n := 0
		for dec.More() {
			// Unmarshal ignores extra array members, even nested values of
			// the wrong type. Reject before descending into untyped input.
			if typ.Kind() == reflect.Array && n >= typ.Len() {
				return fmt.Errorf("too many entries for %s", typ)
			}
			if err := checkShape(dec, typ.Elem()); err != nil {
				return err
			}
			n++
		}
		if typ.Kind() == reflect.Array && n != typ.Len() {
			return fmt.Errorf("wrong length for %s", typ)
		}
	default:
		return nil
	}
	_, err = dec.Token()
	return err
}
