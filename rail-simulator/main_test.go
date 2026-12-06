package main

import (
	"reflect"
	"testing"

	"github.com/segmentio/kafka-go"
)

func TestTopicConfigsUseOnePartition(t *testing.T) {
	configs := topicConfigs([]string{"rail.submission", "rail.settlement"})
	want := []kafka.TopicConfig{
		{Topic: "rail.submission", NumPartitions: 1, ReplicationFactor: 1},
		{Topic: "rail.settlement", NumPartitions: 1, ReplicationFactor: 1},
	}
	if !reflect.DeepEqual(configs, want) {
		t.Fatalf("unexpected topic configs: %+v", configs)
	}
}

func TestMissingTopics(t *testing.T) {
	topics := []string{"rail.submission", "rail.settlement"}
	partitions := []kafka.Partition{{Topic: "rail.submission", ID: 0}, {Topic: "other", ID: 0}}
	if got := missingTopics(topics, partitions); !reflect.DeepEqual(got, []string{"rail.settlement"}) {
		t.Fatalf("missing = %v", got)
	}
	partitions = append(partitions, kafka.Partition{Topic: "rail.settlement", ID: 0})
	if got := missingTopics(topics, partitions); len(got) != 0 {
		t.Fatalf("missing = %v", got)
	}
	if got := missingTopics(topics, nil); !reflect.DeepEqual(got, topics) {
		t.Fatalf("missing = %v", got)
	}
}
