package network

import (
	"context"
	"log"
	"strings"
	"time"
)

type Submission struct {
	PaymentID     string `json:"payment_id"`
	Rail          string `json:"rail"`
	AccountNumber string `json:"account_number"`
	TraceID       []byte `json:"-"`
}

type Settlement struct {
	PaymentID        string    `json:"payment_id"`
	Rail             string    `json:"rail"`
	Result           string    `json:"result"`
	Reason           string    `json:"reason,omitempty"`
	NetworkReference string    `json:"network_reference"`
	DecidedAt        time.Time `json:"decided_at"`
}

func Decide(s Submission, emitted time.Time) Settlement {
	result := Settlement{
		PaymentID: s.PaymentID, Rail: s.Rail, Result: "SETTLED",
		NetworkReference: s.Rail + "-" + s.PaymentID, DecidedAt: emitted.UTC(),
	}
	switch {
	case strings.HasSuffix(s.AccountNumber, "999"):
		result.Result, result.Reason = "REJECTED", "AC04 Closed account number"
	case s.Rail != "BECS" && s.Rail != "NPP" && s.Rail != "RITS" && s.Rail != "SWIFT":
		result.Result, result.Reason = "REJECTED", "Unsupported rail"
	}
	return result
}

// RunBatch owns the BECS queue. At shutdown unreported submissions are resubmitted by the payment workflow.
func RunBatch(ctx context.Context, input <-chan Submission, ticks <-chan time.Time, emit func(Submission)) {
	var queue []Submission
	var number int
	for {
		select {
		case <-ctx.Done():
			return
		case submission := <-input:
			queue = append(queue, submission)
		case <-ticks:
			number++
			log.Printf("BECS batch #%d released: %d payments", number, len(queue))
			for _, submission := range queue {
				emit(submission)
			}
			queue = nil
		}
	}
}
