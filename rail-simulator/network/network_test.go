package network

import (
	"context"
	"testing"
	"time"
)

func TestDecide(t *testing.T) {
	for _, tc := range []struct{ rail, number, result, reason string }{
		{"NPP", "123", "SETTLED", ""}, {"RITS", "123", "SETTLED", ""},
		{"SWIFT", "123", "SETTLED", ""}, {"BECS", "123", "SETTLED", ""},
		{"NPP", "10999", "REJECTED", "AC04 Closed account number"},
		{"OTHER", "123", "REJECTED", "Unsupported rail"},
	} {
		t.Run(tc.rail+tc.number, func(t *testing.T) {
			s := Submission{PaymentID: "pay1", Rail: tc.rail, AccountNumber: tc.number}
			for _, second := range []int64{0, 10} {
				at := time.Unix(second, 0)
				r := Decide(s, at)
				if r.Result != tc.result || r.Reason != tc.reason || r.NetworkReference != tc.rail+"-pay1" || !r.DecidedAt.Equal(at) {
					t.Fatalf("unexpected decision: %+v", r)
				}
			}
		})
	}
}

func TestBECSBatches(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	input := make(chan Submission)
	ticks := make(chan time.Time)
	var released []string
	go RunBatch(ctx, input, ticks, func(s Submission) { released = append(released, s.PaymentID) })
	input <- Submission{PaymentID: "a"}
	input <- Submission{PaymentID: "b"}
	if len(released) != 0 {
		t.Fatal("emitted before tick")
	}
	ticks <- time.Time{}
	input <- Submission{PaymentID: "c"} // Next receive follows completion of the previous batch.
	if len(released) != 2 || released[0] != "a" || released[1] != "b" {
		t.Fatalf("first batch: %v", released)
	}
	ticks <- time.Time{}
	input <- Submission{PaymentID: "d"}
	if len(released) != 3 || released[2] != "c" {
		t.Fatalf("second batch: %v", released)
	}
}
