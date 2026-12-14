package generator

import "testing"

func TestStrictWireFields(t *testing.T) {
	for _, input := range []string{
		`{"seed":0,"s\u0065ed":1}`,
		`{"actors":{"Employees":1}}`,
		`{"runId":null}`,
		"{\"runId\":\"\xff\"}",
	} {
		if _, _, err := ParseManifest([]byte(input)); err == nil {
			t.Fatalf("accepted %q", input)
		}
	}
	for _, input := range []string{
		`{"s":[1,2,3,4],"calls":0,"calls":1}`,
		`{"s":[1,2,3,4],"Calls":0}`,
		`{"s":[1,2,3,4]}`,
		`{"s":[1,2,3],"calls":0}`,
		`{"s":[1,2,3,4,[[1]]],"calls":0}`,
	} {
		if err := decodeStrictJSON([]byte(input), new(PRNGState)); err == nil {
			t.Fatalf("accepted %q", input)
		}
	}
}
