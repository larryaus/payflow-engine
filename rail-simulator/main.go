package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"sync"
	"syscall"
	"time"

	"rail-simulator/network"

	"github.com/segmentio/kafka-go"
)

func env(key, fallback string) string {
	if value := os.Getenv(key); value != "" {
		return value
	}
	return fallback
}

func duration(key, fallback string) time.Duration {
	value, err := time.ParseDuration(env(key, fallback))
	if err != nil || value <= 0 {
		log.Fatalf("Invalid %s duration", key)
	}
	return value
}

// retryDelay paces the loop after a Kafka error so a broken connection does not spin the CPU.
const retryDelay = 2 * time.Second

// waitBeforeRetry sleeps for retryDelay but returns as soon as shutdown begins.
func waitBeforeRetry(ctx context.Context) {
	select {
	case <-ctx.Done():
	case <-time.After(retryDelay):
	}
}

// topicConfigs describes the simulator's topics with 1 partition and replication 1,
// matching payment-service's NewTopic beans.
func topicConfigs(topics []string) []kafka.TopicConfig {
	configs := make([]kafka.TopicConfig, len(topics))
	for i, topic := range topics {
		configs[i] = kafka.TopicConfig{Topic: topic, NumPartitions: 1, ReplicationFactor: 1}
	}
	return configs
}

// missingTopics returns the wanted topics that have no partition in the broker metadata.
func missingTopics(want []string, partitions []kafka.Partition) []string {
	found := make(map[string]bool, len(partitions))
	for _, p := range partitions {
		found[p.Topic] = true
	}
	var missing []string
	for _, topic := range want {
		if !found[topic] {
			missing = append(missing, topic)
		}
	}
	return missing
}

// createTopics creates the topics through the controller (an existing topic counts as
// success) and checks that the broker reports at least one partition for each.
func createTopics(ctx context.Context, broker string, topics []string) error {
	dialer := &kafka.Dialer{Timeout: 10 * time.Second}
	conn, err := dialer.DialContext(ctx, "tcp", broker)
	if err != nil {
		return err
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(10 * time.Second))
	controller, err := conn.Controller()
	if err != nil {
		return fmt.Errorf("find controller: %w", err)
	}
	ctrl, err := dialer.DialContext(ctx, "tcp", net.JoinHostPort(controller.Host, strconv.Itoa(controller.Port)))
	if err != nil {
		return fmt.Errorf("dial controller: %w", err)
	}
	defer ctrl.Close()
	_ = ctrl.SetDeadline(time.Now().Add(10 * time.Second))
	if err := ctrl.CreateTopics(topicConfigs(topics)...); err != nil && !errors.Is(err, kafka.TopicAlreadyExists) {
		return fmt.Errorf("create topics: %w", err)
	}
	partitions, err := conn.ReadPartitions(topics...)
	if err != nil {
		return fmt.Errorf("read partitions: %w", err)
	}
	if missing := missingTopics(topics, partitions); len(missing) > 0 {
		return fmt.Errorf("no partitions yet for %v", missing)
	}
	return nil
}

// ensureTopics retries createTopics until it succeeds; it returns false if ctx is cancelled first.
func ensureTopics(ctx context.Context, broker string, topics ...string) bool {
	for ctx.Err() == nil {
		err := createTopics(ctx, broker, topics)
		if err == nil {
			return true
		}
		if ctx.Err() == nil {
			log.Printf("Ensure topics %v: %v, retrying in %s", topics, err, retryDelay)
			waitBeforeRetry(ctx)
		}
	}
	return false
}

func runNetwork(ctx context.Context) {
	broker := env("KAFKA_BROKER", "kafka:9092")
	// The consumer group must not form before rail.submission exists. If it does, the leader's
	// assignment metadata request auto-creates the topic but assigns 0 partitions, and the
	// partition watcher takes its baseline after creation, so it never sees a change and never
	// rebalances. Creating the topics first is what guarantees a partition on startup.
	if !ensureTopics(ctx, broker, "rail.submission", "rail.settlement") {
		return
	}
	reader := kafka.NewReader(kafka.ReaderConfig{
		Brokers: []string{broker}, Topic: "rail.submission", GroupID: "rail-simulator",
		StartOffset: kafka.FirstOffset, CommitInterval: 0,
		// Harmless extra: reacts to later partition-count changes. It cannot fix the startup race
		// above (its baseline is taken after the topic exists); ensureTopics does that.
		WatchPartitionChanges: true, PartitionWatchInterval: 5 * time.Second,
	})
	defer reader.Close()
	writer := &kafka.Writer{
		Addr: kafka.TCP(broker), Topic: "rail.settlement", Balancer: &kafka.Hash{},
		RequiredAcks: kafka.RequireAll,
		// Writes are synchronous; the default 1s batch timeout would delay every settlement
		// (and a BECS batch of K by about K seconds).
		BatchTimeout: 10 * time.Millisecond,
	}
	defer writer.Close()

	emit := func(s network.Submission) {
		result := network.Decide(s, time.Now())
		value, err := json.Marshal(result)
		if err != nil {
			log.Printf("Encode settlement %s: %v", s.PaymentID, err)
			return
		}
		msg := kafka.Message{Key: []byte(s.PaymentID), Value: value}
		if s.TraceID != nil {
			msg.Headers = []kafka.Header{{Key: "X-Trace-Id", Value: s.TraceID}}
		}
		if err := writer.WriteMessages(ctx, msg); err != nil {
			log.Printf("Write settlement %s: %v", s.PaymentID, err)
		}
	}

	delays := map[string]time.Duration{
		"NPP": duration("NPP_LATENCY", "2s"), "RITS": duration("RITS_LATENCY", "5s"),
		"SWIFT": duration("SWIFT_LATENCY", "20s"),
	}
	batch := make(chan network.Submission)
	ticker := time.NewTicker(duration("BECS_BATCH_INTERVAL", "60s"))
	defer ticker.Stop()
	var workers sync.WaitGroup
	workers.Add(1)
	go func() {
		defer workers.Done()
		network.RunBatch(ctx, batch, ticker.C, emit)
	}()
	defer workers.Wait()
	for ctx.Err() == nil {
		msg, err := reader.FetchMessage(ctx)
		if err != nil {
			if ctx.Err() == nil {
				log.Printf("Fetch submission: %v, retrying in %s", err, retryDelay)
				waitBeforeRetry(ctx)
			}
			continue
		}
		// At most once: a crash after this synchronous commit can lose the result.
		// The payment workflow resubmits any order still awaiting a decision when its recheck timer fires.
		if err := reader.CommitMessages(ctx, msg); err != nil {
			if ctx.Err() == nil {
				log.Printf("Commit submission: %v, retrying in %s", err, retryDelay)
				waitBeforeRetry(ctx)
			}
			continue
		}
		var s network.Submission
		if err := json.Unmarshal(msg.Value, &s); err != nil || s.PaymentID == "" || s.PaymentID != string(msg.Key) || s.Rail == "" || s.AccountNumber == "" {
			log.Printf("Skipping malformed submission at offset %d", msg.Offset)
			continue
		}
		for _, h := range msg.Headers {
			if h.Key == "X-Trace-Id" {
				s.TraceID = h.Value
			}
		}
		if s.Rail == "BECS" {
			select {
			case batch <- s:
			case <-ctx.Done():
			}
			continue
		}
		workers.Add(1)
		go func(s network.Submission) {
			defer workers.Done()
			timer := time.NewTimer(delays[s.Rail])
			defer timer.Stop()
			select {
			case <-timer.C:
				emit(s)
			case <-ctx.Done():
			}
		}(s)
	}
}

func main() {
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer stop()
	mux := http.NewServeMux()
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"status":"ok"}`))
	})
	server := &http.Server{Addr: ":" + env("PORT", "8086"), Handler: mux}
	done := make(chan struct{})
	go func() {
		runNetwork(ctx)
		close(done)
	}()
	go func() {
		if err := server.ListenAndServe(); !errors.Is(err, http.ErrServerClosed) {
			log.Printf("HTTP server error: %v", err)
			stop()
		}
	}()
	<-ctx.Done()
	shutdown, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := server.Shutdown(shutdown); err != nil {
		log.Printf("HTTP shutdown: %v", err)
	}
	<-done
}
