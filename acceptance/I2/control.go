package main

import (
	worker "bank/simulation/runtime"
	"bank/simulation/runtime/control"
	pb "bank/simulation/worker/v1"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials"
	"google.golang.org/grpc/status"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"time"
)

func roots(dir string) *x509.CertPool {
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(read(filepath.Join(dir, "ca.crt"))) {
		panic("invalid synthetic CA")
	}
	return pool
}
func identity(dir, name string) tls.Certificate {
	id, err := tls.LoadX509KeyPair(filepath.Join(dir, name+".crt"), filepath.Join(dir, name+".key"))
	check(err)
	return id
}
func serveControl(w *worker.Worker, dir string) (string, func()) {
	server, err := control.NewServer(w, identity(dir, "worker"), roots(dir))
	check(err)
	listener, err := control.ListenLocal()
	check(err)
	go func() { check(server.Serve(listener)) }()
	return listener.Addr().String(), server.Stop
}

// A separate controller process receives the endpoint and its own identity.
func remote(ctx context.Context, dir, addr, run, method, id string, version uint64) *pb.RunStatus {
	exe, err := os.Executable()
	check(err)
	cmd := exec.CommandContext(ctx, exe, dir, "control", addr, run, method, id, strconv.FormatUint(version, 10))
	cmd.Stderr = os.Stderr
	raw, err := cmd.Output()
	check(err)
	var result pb.RunStatus
	check(json.Unmarshal(raw, &result))
	return &result
}
func controller(dir string, args []string) {
	addr, run, method, id := args[0], args[1], args[2], args[3]
	version, err := strconv.ParseUint(args[4], 10, 64)
	check(err)
	config := &tls.Config{MinVersion: tls.VersionTLS13, RootCAs: roots(dir)}
	switch method {
	case "ForeignCertificate":
		config.Certificates = []tls.Certificate{identity(dir, "foreign")}
	case "MissingCertificate":
	default:
		config.Certificates = []tls.Certificate{identity(dir, "controller")}
	}
	conn, err := grpc.NewClient(addr, grpc.WithTransportCredentials(credentials.NewTLS(config)))
	check(err)
	defer conn.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	client := pb.NewWorkerControlClient(conn)
	req := &pb.RunCommand{RunId: run, CommandId: id, ExpectedRunVersion: version}
	var result *pb.RunStatus
	switch method {
	case "StartRun":
		result, err = client.StartRun(ctx, req)
	case "PauseRun":
		result, err = client.PauseRun(ctx, req)
	case "ResumeRun":
		result, err = client.ResumeRun(ctx, req)
	case "GetRunStatus":
		result, err = client.GetRunStatus(ctx, req)
	case "ForeignCertificate", "MissingCertificate":
		_, err = client.GetRunStatus(ctx, req)
		want := codes.PermissionDenied
		if method == "MissingCertificate" {
			want = codes.Unavailable
		}
		if status.Code(err) != want {
			panic(fmt.Sprintf("%s returned %v", method, err))
		}
		result = &pb.RunStatus{}
		err = nil
	case "CheckDenials":
		wrong := &pb.RunCommand{RunId: "another-run", CommandId: "probe"}
		_, err = client.StartRun(ctx, wrong)
		if status.Code(err) != codes.PermissionDenied {
			panic(fmt.Sprintf("wrong-run control: %v", err))
		}
		_, err = client.PauseRun(ctx, req)
		if status.Code(err) != codes.Aborted {
			panic(fmt.Sprintf("stale control: %v", err))
		}
		result, err = client.GetRunStatus(ctx, req)
	default:
		panic("unknown RPC")
	}
	check(err)
	check(json.NewEncoder(os.Stdout).Encode(result))
}
