// Command peerledger is the independent simulated peer settlement ledger CLI (P1).
package main

import (
	"encoding/json"
	"flag"
	"fmt"
	"os"

	peerstore "bank/peers"
)

func main() {
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "Usage: peerledger <record|export|verify> [flags]")
		os.Exit(2)
	}
	switch os.Args[1] {
	case "record":
		fs := flag.NewFlagSet("record", flag.ExitOnError)
		dir := fs.String("dir", "", "peer store directory")
		runID := fs.String("run", "", "simulation run id")
		peerCode := fs.String("peer", "", "peer code")
		adapter := fs.String("adapter", "SIM-IPN", "simulated adapter")
		stmtRef := fs.String("settlement-ref", "", "settlement reference")
		lineNo := fs.Int("line-no", 1, "line number")
		extRef := fs.String("external-ref", "", "external reference")
		peerRef := fs.String("peer-ref", "", "peer reference")
		book := fs.String("book", "CONV", "accounting book")
		amount := fs.Int64("amount", 0, "amount in piastres")
		direction := fs.String("direction", "OUTGOING", "OUTGOING or INCOMING")
		cutoff := fs.String("cutoff", "", "cutoff date YYYY-MM-DD")
		settleDate := fs.String("settlement-date", "", "settlement date YYYY-MM-DD")
		_ = fs.Parse(os.Args[2:])

		store, err := peerstore.Open(*dir)
		must(err)
		saved, err := store.RecordLine(peerstore.JournalLine{
			RunID:          *runID,
			PeerCode:       *peerCode,
			Adapter:        *adapter,
			SettlementRef:  *stmtRef,
			LineNo:         *lineNo,
			ExternalRef:    *extRef,
			PeerRef:        *peerRef,
			Book:           *book,
			Currency:       "EGP",
			AmountPiastres: *amount,
			Direction:      *direction,
			CutoffDate:     *cutoff,
			SettlementDate: *settleDate,
		})
		must(err)
		out, err := json.Marshal(saved)
		must(err)
		fmt.Println(string(out))

	case "export":
		fs := flag.NewFlagSet("export", flag.ExitOnError)
		dir := fs.String("dir", "", "peer store directory")
		runID := fs.String("run", "", "simulation run id")
		adapter := fs.String("adapter", "SIM-IPN", "simulated adapter")
		peerCode := fs.String("peer", "", "peer code")
		stmtRef := fs.String("statement-ref", "", "statement reference")
		book := fs.String("book", "CONV", "accounting book")
		cutoff := fs.String("cutoff", "", "cutoff date YYYY-MM-DD")
		_ = fs.Parse(os.Args[2:])

		store, err := peerstore.Open(*dir)
		must(err)
		stmt, _, err := store.ExportStatement(*runID, *adapter, *peerCode, *stmtRef, *book, *cutoff)
		must(err)
		out, err := json.MarshalIndent(stmt, "", "  ")
		must(err)
		fmt.Println(string(out))

	case "verify":
		fs := flag.NewFlagSet("verify", flag.ExitOnError)
		dir := fs.String("dir", "", "peer store directory")
		digest := fs.String("digest", "", "artifact sha256 digest")
		_ = fs.Parse(os.Args[2:])

		store, err := peerstore.Open(*dir)
		must(err)
		_, err = store.VerifyArtifact(*digest)
		must(err)
		fmt.Println(`{"verified":true}`)

	default:
		fmt.Fprintf(os.Stderr, "Unknown subcommand: %s\n", os.Args[1])
		os.Exit(2)
	}
}

func must(err error) {
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}
