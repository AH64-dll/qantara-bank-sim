// bankctl controls a single simulated run using its controller certificate.
package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"time"

	"bank/simulation/generator"
	pb "bank/simulation/worker/v1"
	"google.golang.org/grpc"
	"google.golang.org/grpc/credentials"
	"google.golang.org/protobuf/encoding/protojson"
)

func run(args []string, out io.Writer) error {
	flags := flag.NewFlagSet("bankctl", flag.ContinueOnError)
	endpoint := flags.String("endpoint", "", "worker host:port")
	runID := flags.String("run", "", "simulation identifier")
	id := flags.String("id", "", "stable command identifier for mutations")
	version := flags.Uint64("version", 0, "expected worker version")
	ca := flags.String("ca", "", "simulation CA PEM file")
	cert := flags.String("cert", "", "controller certificate PEM file")
	key := flags.String("key", "", "controller private key PEM file")
	if err := flags.Parse(args); err != nil {
		return err
	}
	if flags.NArg() != 1 || *endpoint == "" || !generator.IsValidIdentifier(*runID) {
		return errors.New("specify endpoint, run and one of start, pause, resume or status")
	}
	method := flags.Arg(0)
	switch method {
	case "start", "pause", "resume":
		if !generator.IsValidIdentifier(*id) {
			return errors.New("mutations require a stable command ID")
		}
	case "status":
	default:
		return errors.New("unknown control operation")
	}
	issuer, err := os.ReadFile(*ca)
	if err != nil {
		return err
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(issuer) {
		return errors.New("invalid CA bundle")
	}
	controller, err := tls.LoadX509KeyPair(*cert, *key)
	if err != nil {
		return err
	}
	config := &tls.Config{MinVersion: tls.VersionTLS13, RootCAs: pool, Certificates: []tls.Certificate{controller}}
	conn, err := grpc.NewClient(*endpoint, grpc.WithTransportCredentials(credentials.NewTLS(config)))
	if err != nil {
		return err
	}
	defer conn.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	c := pb.NewWorkerControlClient(conn)
	operations := map[string]func(context.Context, *pb.RunCommand, ...grpc.CallOption) (*pb.RunStatus, error){"status": c.GetRunStatus, "start": c.StartRun, "pause": c.PauseRun, "resume": c.ResumeRun}
	result, err := operations[method](ctx, &pb.RunCommand{RunId: *runID, CommandId: *id, ExpectedRunVersion: *version})
	if err != nil {
		return err
	}
	raw, err := protojson.MarshalOptions{EmitUnpopulated: true}.Marshal(result)
	if err != nil {
		return err
	}
	_, err = fmt.Fprintln(out, string(raw))
	return err
}
func main() {
	if err := run(os.Args[1:], os.Stdout); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
