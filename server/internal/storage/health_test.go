package storage

import (
	"context"
	"testing"
	"time"
)

func TestHealthSyncAndSummaries(t *testing.T) {
	ctx := context.Background()
	store, err := Open(ctx, t.TempDir())
	if err != nil {
		t.Fatalf("open store: %v", err)
	}
	defer func() { _ = store.Close() }()

	now := time.Now().Unix()
	today := time.Unix(now, 0).Format("2006-01-02")

	rec, err := store.SaveHealthSync(ctx, HealthSyncInput{
		Day:                 today,
		Steps:               4200,
		Calories:            210,
		DistanceMeters:      3100,
		Floors:              6,
		ElevationGainMeters: 19,
		SleepMinutes:        435,
		SleepStartAt:        now - 30000,
		SleepEndAt:          now - 3900,
		HeartRateSamples: []HeartRateSample{
			{BPM: 68, Timestamp: now - 300},
			{BPM: 92, Timestamp: now - 120},
		},
		Source: "watch6",
	})
	if err != nil {
		t.Fatalf("first health sync: %v", err)
	}
	if rec.Steps != 4200 || rec.Floors != 6 || rec.ElevationGainMeters != 19 || rec.SleepMinutes != 435 ||
		rec.LastBPM != 92 || rec.HeartRateMin != 68 || rec.HeartRateMax != 92 {
		t.Fatalf("unexpected first daily health record: %+v", rec)
	}

	// Lower step value in an out-of-order sync must not regress cumulative daily steps.
	rec2, err := store.SaveHealthSync(ctx, HealthSyncInput{
		Day:                 today,
		Steps:               3900,
		Calories:            260,
		DistanceMeters:      3500,
		Floors:              4,
		ElevationGainMeters: 24,
		SleepMinutes:        410,
		HeartRateSamples: []HeartRateSample{
			{BPM: 74, Timestamp: now},
		},
	})
	if err != nil {
		t.Fatalf("second health sync: %v", err)
	}
	if rec2.Steps != 4200 || rec2.Calories != 260 || rec2.Floors != 6 || rec2.ElevationGainMeters != 24 ||
		rec2.SleepMinutes != 435 || rec2.LastBPM != 74 {
		t.Fatalf("unexpected merged daily health record: %+v", rec2)
	}

	days, err := store.ListDailyHealth(ctx, 7)
	if err != nil || len(days) != 1 {
		t.Fatalf("expected 1 daily row, got len=%d err=%v", len(days), err)
	}

	samples, err := store.ListRecentHeartRateSamples(ctx, 10)
	if err != nil || len(samples) != 3 || samples[0].BPM != 68 || samples[2].BPM != 74 {
		t.Fatalf("unexpected heart rate samples: %+v err=%v", samples, err)
	}
}
