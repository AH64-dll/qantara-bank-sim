// Package control serves the v1 worker protocol over mutually authenticated TLS.
package control

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"net"

	"bank/simulation/generator"
	worker "bank/simulation/runtime"
	pb "bank/simulation/worker/v1"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials"
	"google.golang.org/grpc/peer"
	"google.golang.org/grpc/status"
)

type service struct {
	pb.UnimplementedWorkerControlServer
	worker *worker.Worker
	run    string
}

// NewServer binds this worker to a run. The local simulation CA issues the
// controller URI SAN only to operators authorized to control that run.
func NewServer(w *worker.Worker, identity tls.Certificate, controllers *x509.CertPool) (*grpc.Server, error) {
	if w == nil || controllers == nil || len(identity.Certificate) == 0 {
		return nil, errors.New("missing worker TLS identity or controller roots")
	}
	current, _ := w.Status()
	s := grpc.NewServer(grpc.Creds(credentials.NewTLS(&tls.Config{MinVersion: tls.VersionTLS13, Certificates: []tls.Certificate{identity}, ClientAuth: tls.RequireAndVerifyClientCert, ClientCAs: controllers})))
	pb.RegisterWorkerControlServer(s, &service{worker: w, run: current.RunID})
	return s, nil
}

// ListenLocal allocates a loopback TCP address for the local deployment.
func ListenLocal() (net.Listener, error) { return net.Listen("tcp4", "127.0.0.1:0") }

func (s *service) handle(ctx context.Context, op string, req *pb.RunCommand) (*pb.RunStatus, error) {
	p, ok := peer.FromContext(ctx)
	if !ok {
		return nil, status.Error(codes.Unauthenticated, "missing TLS peer")
	}
	info, ok := p.AuthInfo.(credentials.TLSInfo)
	if !ok || len(info.State.VerifiedChains) == 0 {
		return nil, status.Error(codes.Unauthenticated, "unverified controller")
	}
	allowed := false
	for _, uri := range info.State.VerifiedChains[0][0].URIs {
		if uri.String() == "spiffe://bank.sim/controller/"+s.run {
			allowed = true
			break
		}
	}
	if !allowed || req.GetRunId() != s.run {
		return nil, status.Error(codes.PermissionDenied, "controller outside run scope")
	}
	if err := ctx.Err(); err != nil {
		return nil, status.FromContextError(err).Err()
	}
	var result worker.Status
	if op == "GetRunStatus" {
		result, _ = s.worker.Status()
	} else {
		if !generator.IsValidIdentifier(req.GetCommandId()) {
			return nil, status.Error(codes.InvalidArgument, "invalid command ID")
		}
		var err error
		result, err = s.worker.Control(op, req.CommandId, req.ExpectedRunVersion)
		switch {
		case err == nil:
		case errors.Is(err, worker.ErrConflict):
			return nil, status.Error(codes.AlreadyExists, "command ID conflict")
		case errors.Is(err, worker.ErrVersion):
			return nil, status.Error(codes.Aborted, "stale version")
		case errors.Is(err, worker.ErrState):
			return nil, status.Error(codes.FailedPrecondition, "invalid transition")
		default:
			return nil, status.Error(codes.Unavailable, "worker journal unavailable")
		}
	}
	return &pb.RunStatus{RunId: result.RunID, State: pb.RunStatus_State(pb.RunStatus_State_value[result.State]), Version: result.Version, CommittedOrdinal: result.CommittedOrdinal, CheckpointRef: result.CheckpointRef}, nil
}
func (s *service) StartRun(ctx context.Context, req *pb.RunCommand) (*pb.RunStatus, error) {
	return s.handle(ctx, "StartRun", req)
}
func (s *service) PauseRun(ctx context.Context, req *pb.RunCommand) (*pb.RunStatus, error) {
	return s.handle(ctx, "PauseRun", req)
}
func (s *service) ResumeRun(ctx context.Context, req *pb.RunCommand) (*pb.RunStatus, error) {
	return s.handle(ctx, "ResumeRun", req)
}
func (s *service) GetRunStatus(ctx context.Context, req *pb.RunCommand) (*pb.RunStatus, error) {
	return s.handle(ctx, "GetRunStatus", req)
}
