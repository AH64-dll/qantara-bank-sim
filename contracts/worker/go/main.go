package main

import (
	"bytes"
	"context"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"

	workerv1 "bank/contracts/worker/build/go/simulation/worker/v1"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/status"
	"google.golang.org/grpc/test/bufconn"
	"google.golang.org/protobuf/proto"
)

// Compile-time assertions on generated WorkerControl gRPC client and server signatures.
type expectedClient interface {
	StartRun(ctx context.Context, in *workerv1.RunCommand, opts ...grpc.CallOption) (*workerv1.RunStatus, error)
	PauseRun(ctx context.Context, in *workerv1.RunCommand, opts ...grpc.CallOption) (*workerv1.RunStatus, error)
	ResumeRun(ctx context.Context, in *workerv1.RunCommand, opts ...grpc.CallOption) (*workerv1.RunStatus, error)
	GetRunStatus(ctx context.Context, in *workerv1.RunCommand, opts ...grpc.CallOption) (*workerv1.RunStatus, error)
}

type expectedServer interface {
	StartRun(context.Context, *workerv1.RunCommand) (*workerv1.RunStatus, error)
	PauseRun(context.Context, *workerv1.RunCommand) (*workerv1.RunStatus, error)
	ResumeRun(context.Context, *workerv1.RunCommand) (*workerv1.RunStatus, error)
	GetRunStatus(context.Context, *workerv1.RunCommand) (*workerv1.RunStatus, error)
}

var (
	_ expectedClient = (workerv1.WorkerControlClient)(nil)
	_ expectedServer = (*workerv1.UnimplementedWorkerControlServer)(nil)
)

type vectorSpec struct {
	Service struct {
		Name    string `json:"name"`
		Methods []struct {
			Name         string `json:"name"`
			FullName     string `json:"fullName"`
			RequestType  string `json:"requestType"`
			ResponseType string `json:"responseType"`
		} `json:"methods"`
	} `json:"service"`
	States []struct {
		Name   string `json:"name"`
		Number int32  `json:"number"`
	} `json:"states"`
	Commands []commandVector `json:"commands"`
	Statuses []statusVector  `json:"statuses"`
	Invalid  []struct {
		ID     string `json:"id"`
		Target string `json:"target"`
		Hex    string `json:"hex"`
	} `json:"invalid_wire"`
}

type commandVector struct {
	ID                 string `json:"id"`
	RunID              string `json:"run_id"`
	CommandID          string `json:"command_id"`
	ExpectedRunVersion string `json:"expected_run_version"`
}

type statusVector struct {
	ID               string `json:"id"`
	RunID            string `json:"run_id"`
	Version          string `json:"version"`
	State            string `json:"state"`
	StateNumber      int32  `json:"state_number"`
	CommittedOrdinal string `json:"committed_ordinal"`
	CheckpointRef    string `json:"checkpoint_ref"`
}

func main() {
	if len(os.Args) != 3 {
		fatalf("usage: worker-proof <vectors.json> <buildDir>")
	}
	vectorsPath, buildDir := os.Args[1], os.Args[2]
	raw, err := os.ReadFile(vectorsPath)
	must(err)

	var spec vectorSpec
	must(json.Unmarshal(raw, &spec))

	verifyServiceDescriptor(&spec)
	verifyEnumTable(&spec)
	verifyInvalidWire(&spec)
	verifyBufconnGRPC()

	wireHex, order := roundTripVectors(&spec, buildDir)
	writeSummary(&spec, wireHex, order, filepath.Join(buildDir, "go-summary.json"))
	fmt.Println("go: verified Java->Go->Java & Go->Java wire vectors and passed bufconn WorkerControl gRPC checks")
}

func verifyServiceDescriptor(spec *vectorSpec) {
	desc := workerv1.WorkerControl_ServiceDesc
	require(desc.ServiceName == spec.Service.Name, "ServiceName mismatch: %s", desc.ServiceName)
	require(len(desc.Streams) == 0, "expected 0 streaming RPCs, got %d", len(desc.Streams))
	require(len(desc.Methods) == len(spec.Service.Methods), "method count mismatch: %d", len(desc.Methods))

	actual := make(map[string]bool, len(desc.Methods))
	for _, m := range desc.Methods {
		actual[desc.ServiceName+"/"+m.MethodName] = true
	}
	for _, expected := range spec.Service.Methods {
		require(actual[expected.FullName], "missing gRPC method: %s", expected.FullName)
	}
}

func verifyEnumTable(spec *vectorSpec) {
	require(len(workerv1.RunStatus_State_name) == len(spec.States),
		"enum count mismatch: %d", len(workerv1.RunStatus_State_name))
	for _, s := range spec.States {
		name, ok := workerv1.RunStatus_State_name[s.Number]
		require(ok && name == s.Name, "enum name mismatch for %d: got %q", s.Number, name)
		num, ok := workerv1.RunStatus_State_value[s.Name]
		require(ok && num == s.Number, "enum number mismatch for %s: got %d", s.Name, num)
		require(workerv1.RunStatus_State(s.Number).String() == s.Name, "String() mismatch for %s", s.Name)
	}
}

func verifyInvalidWire(spec *vectorSpec) {
	for _, bad := range spec.Invalid {
		raw, err := hex.DecodeString(bad.Hex)
		must(err)
		switch bad.Target {
		case "RunCommand":
			var msg workerv1.RunCommand
			require(proto.Unmarshal(raw, &msg) != nil, "expected Go unmarshal error for %s", bad.ID)
		case "RunStatus":
			var msg workerv1.RunStatus
			require(proto.Unmarshal(raw, &msg) != nil, "expected Go unmarshal error for %s", bad.ID)
		default:
			fatalf("unknown invalid_wire target: %s", bad.Target)
		}
	}
}

type inMemoryWorkerControl struct {
	workerv1.UnimplementedWorkerControlServer
	prior   map[string]*workerv1.RunStatus
	current *workerv1.RunStatus
}

func (s *inMemoryWorkerControl) apply(req *workerv1.RunCommand, state workerv1.RunStatus_State, version, ordinal uint64, checkpoint string) (*workerv1.RunStatus, error) {
	if prev, ok := s.prior[req.GetCommandId()]; ok {
		return proto.Clone(prev).(*workerv1.RunStatus), nil
	}
	if req.GetExpectedRunVersion() != s.current.GetVersion() {
		return nil, status.Error(codes.FailedPrecondition, "version mismatch")
	}
	next := &workerv1.RunStatus{
		RunId:            req.GetRunId(),
		Version:          version,
		State:            state,
		CommittedOrdinal: ordinal,
		CheckpointRef:    checkpoint,
	}
	s.current = next
	s.prior[req.GetCommandId()] = proto.Clone(next).(*workerv1.RunStatus)
	return proto.Clone(next).(*workerv1.RunStatus), nil
}

func (s *inMemoryWorkerControl) StartRun(_ context.Context, req *workerv1.RunCommand) (*workerv1.RunStatus, error) {
	return s.apply(req, workerv1.RunStatus_RUNNING, 1, 10, "chk-start")
}

func (s *inMemoryWorkerControl) PauseRun(_ context.Context, req *workerv1.RunCommand) (*workerv1.RunStatus, error) {
	const highBit uint64 = 1 << 63
	return s.apply(req, workerv1.RunStatus_PAUSED, highBit, highBit, "chk-pause")
}

func (s *inMemoryWorkerControl) ResumeRun(_ context.Context, req *workerv1.RunCommand) (*workerv1.RunStatus, error) {
	const maxU64 uint64 = ^uint64(0)
	return s.apply(req, workerv1.RunStatus_RUNNING, maxU64, maxU64, "chk-resume")
}

func (s *inMemoryWorkerControl) GetRunStatus(_ context.Context, _ *workerv1.RunCommand) (*workerv1.RunStatus, error) {
	return proto.Clone(s.current).(*workerv1.RunStatus), nil
}

func verifyBufconnGRPC() {
	lis := bufconn.Listen(1 << 20)
	srv := grpc.NewServer()
	workerv1.RegisterWorkerControlServer(srv, &inMemoryWorkerControl{
		prior:   make(map[string]*workerv1.RunStatus),
		current: &workerv1.RunStatus{},
	})
	go func() { _ = srv.Serve(lis) }()
	defer srv.Stop()

	conn, err := grpc.NewClient(
		"passthrough:///bufnet",
		grpc.WithContextDialer(func(ctx context.Context, _ string) (net.Conn, error) {
			return lis.DialContext(ctx)
		}),
		grpc.WithTransportCredentials(insecure.NewCredentials()),
	)
	must(err)
	defer conn.Close()

	client := workerv1.NewWorkerControlClient(conn)
	ctx := context.Background()

	started, err := client.StartRun(ctx, &workerv1.RunCommand{
		RunId:              "run-7",
		CommandId:          "cmd-start-001",
		ExpectedRunVersion: 0,
	})
	must(err)
	require(started.GetState() == workerv1.RunStatus_RUNNING && started.GetVersion() == 1, "StartRun mismatch")

	replayed, err := client.StartRun(ctx, &workerv1.RunCommand{
		RunId:              "run-7",
		CommandId:          "cmd-start-001",
		ExpectedRunVersion: 999,
	})
	must(err)
	require(proto.Equal(started, replayed), "idempotent StartRun replay mismatch")

	const highBit uint64 = 1 << 63
	const maxU64 uint64 = ^uint64(0)

	paused, err := client.PauseRun(ctx, &workerv1.RunCommand{
		RunId:              "run-7",
		CommandId:          "cmd-pause-002",
		ExpectedRunVersion: 1,
	})
	must(err)
	require(paused.GetState() == workerv1.RunStatus_PAUSED && paused.GetVersion() == highBit, "PauseRun mismatch")

	resumed, err := client.ResumeRun(ctx, &workerv1.RunCommand{
		RunId:              "run-7",
		CommandId:          "cmd-resume-003",
		ExpectedRunVersion: highBit,
	})
	must(err)
	require(resumed.GetState() == workerv1.RunStatus_RUNNING &&
		resumed.GetVersion() == maxU64 &&
		resumed.GetCommittedOrdinal() == maxU64, "ResumeRun mismatch")

	polled, err := client.GetRunStatus(ctx, &workerv1.RunCommand{
		RunId:              "run-7",
		CommandId:          "cmd-status-004",
		ExpectedRunVersion: maxU64,
	})
	must(err)
	require(proto.Equal(resumed, polled), "GetRunStatus mismatch")
}

func roundTripVectors(spec *vectorSpec, buildDir string) (map[string]string, []string) {
	javaOut := filepath.Join(buildDir, "wire", "java-out")
	goRT := filepath.Join(buildDir, "wire", "go-roundtrip")
	goOut := filepath.Join(buildDir, "wire", "go-out")
	must(os.MkdirAll(goRT, 0o755))
	must(os.MkdirAll(goOut, 0o755))

	marshal := proto.MarshalOptions{Deterministic: true}
	wireHex := make(map[string]string)
	var order []string

	for _, c := range spec.Commands {
		order = append(order, c.ID)
		javaBytes, err := os.ReadFile(filepath.Join(javaOut, c.ID+".bin"))
		must(err)

		var decoded workerv1.RunCommand
		must(proto.Unmarshal(javaBytes, &decoded))
		assertCommandMatches(c.ID+" (java->go)", c, &decoded)

		rtBytes, err := marshal.Marshal(&decoded)
		must(err)
		must(os.WriteFile(filepath.Join(goRT, c.ID+".bin"), rtBytes, 0o644))

		fresh := &workerv1.RunCommand{
			RunId:              c.RunID,
			CommandId:          c.CommandID,
			ExpectedRunVersion: parseU64(c.ExpectedRunVersion),
		}
		freshBytes, err := marshal.Marshal(fresh)
		must(err)
		if c.ID == "cmd_zero" {
			require(len(freshBytes) == 0, "expected 0-byte proto3 encoding for cmd_zero")
		}
		require(bytes.Equal(javaBytes, rtBytes), "wire mismatch java-out vs go-roundtrip for %s", c.ID)
		require(bytes.Equal(javaBytes, freshBytes), "wire mismatch java-out vs go-out for %s", c.ID)
		must(os.WriteFile(filepath.Join(goOut, c.ID+".bin"), freshBytes, 0o644))
		wireHex[c.ID] = hex.EncodeToString(freshBytes)
	}

	for _, s := range spec.Statuses {
		order = append(order, s.ID)
		javaBytes, err := os.ReadFile(filepath.Join(javaOut, s.ID+".bin"))
		must(err)

		var decoded workerv1.RunStatus
		must(proto.Unmarshal(javaBytes, &decoded))
		assertStatusMatches(s.ID+" (java->go)", s, &decoded)

		rtBytes, err := marshal.Marshal(&decoded)
		must(err)
		must(os.WriteFile(filepath.Join(goRT, s.ID+".bin"), rtBytes, 0o644))

		fresh := &workerv1.RunStatus{
			RunId:            s.RunID,
			Version:          parseU64(s.Version),
			State:            workerv1.RunStatus_State(s.StateNumber),
			CommittedOrdinal: parseU64(s.CommittedOrdinal),
			CheckpointRef:    s.CheckpointRef,
		}
		freshBytes, err := marshal.Marshal(fresh)
		must(err)
		if s.ID == "status_zero" {
			require(len(freshBytes) == 0, "expected 0-byte proto3 encoding for status_zero")
		}
		require(bytes.Equal(javaBytes, rtBytes), "wire mismatch java-out vs go-roundtrip for %s", s.ID)
		require(bytes.Equal(javaBytes, freshBytes), "wire mismatch java-out vs go-out for %s", s.ID)
		must(os.WriteFile(filepath.Join(goOut, s.ID+".bin"), freshBytes, 0o644))
		wireHex[s.ID] = hex.EncodeToString(freshBytes)
	}
	return wireHex, order
}

func assertCommandMatches(label string, expected commandVector, actual *workerv1.RunCommand) {
	require(actual.GetRunId() == expected.RunID, "%s: run_id mismatch", label)
	require(actual.GetCommandId() == expected.CommandID, "%s: command_id mismatch", label)
	require(strconv.FormatUint(actual.GetExpectedRunVersion(), 10) == expected.ExpectedRunVersion,
		"%s: expected_run_version mismatch", label)
}

func assertStatusMatches(label string, expected statusVector, actual *workerv1.RunStatus) {
	require(actual.GetRunId() == expected.RunID, "%s: run_id mismatch", label)
	require(strconv.FormatUint(actual.GetVersion(), 10) == expected.Version, "%s: version mismatch", label)
	require(actual.GetState().String() == expected.State, "%s: state name mismatch", label)
	require(int32(actual.GetState()) == expected.StateNumber, "%s: state number mismatch", label)
	require(strconv.FormatUint(actual.GetCommittedOrdinal(), 10) == expected.CommittedOrdinal,
		"%s: committed_ordinal mismatch", label)
	require(actual.GetCheckpointRef() == expected.CheckpointRef, "%s: checkpoint_ref mismatch", label)
}

func writeSummary(_ *vectorSpec, wireHex map[string]string, order []string, outPath string) {
	desc := workerv1.WorkerControl_ServiceDesc
	methods := make([]string, 0, len(desc.Methods))
	for _, m := range desc.Methods {
		methods = append(methods, desc.ServiceName+"/"+m.MethodName)
	}
	sort.Strings(methods)

	nums := make([]int, 0, len(workerv1.RunStatus_State_name))
	for n := range workerv1.RunStatus_State_name {
		nums = append(nums, int(n))
	}
	sort.Ints(nums)
	states := make([]string, 0, len(nums))
	for _, n := range nums {
		states = append(states, fmt.Sprintf("%d:%s", n, workerv1.RunStatus_State_name[int32(n)]))
	}

	var b strings.Builder
	b.WriteString("{\n")
	fmt.Fprintf(&b, "  \"service\": %q,\n", desc.ServiceName)
	b.WriteString("  \"methods\": [")
	for i, m := range methods {
		if i > 0 {
			b.WriteString(", ")
		}
		fmt.Fprintf(&b, "%q", m)
	}
	b.WriteString("],\n")
	b.WriteString("  \"states\": [")
	for i, s := range states {
		if i > 0 {
			b.WriteString(", ")
		}
		fmt.Fprintf(&b, "%q", s)
	}
	b.WriteString("],\n")
	b.WriteString("  \"wireHex\": {\n")
	for i, k := range order {
		fmt.Fprintf(&b, "    %q: %q", k, wireHex[k])
		if i+1 < len(order) {
			b.WriteString(",")
		}
		b.WriteString("\n")
	}
	b.WriteString("  }\n")
	b.WriteString("}\n")
	must(os.WriteFile(outPath, []byte(b.String()), 0o644))
}

func parseU64(s string) uint64 {
	v, err := strconv.ParseUint(s, 10, 64)
	must(err)
	return v
}

func require(cond bool, format string, args ...any) {
	if !cond {
		fatalf(format, args...)
	}
}

func must(err error) {
	if err != nil {
		fatalf("%v", err)
	}
}

func fatalf(format string, args ...any) {
	fmt.Fprintf(os.Stderr, "worker-proof (go): "+format+"\n", args...)
	os.Exit(1)
}
