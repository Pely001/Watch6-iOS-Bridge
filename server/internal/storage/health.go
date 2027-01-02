package storage

import (
	"context"
	"database/sql"
	"fmt"
	"time"
)

// DailyHealthRecord stores aggregated daily telemetry synced from the Wear OS watch.
type DailyHealthRecord struct {
	Day                 string  `json:"day"`
	Steps               int64   `json:"steps"`
	Calories            int64   `json:"calories"`
	DistanceMeters      int64   `json:"distanceMeters"`
	Floors              int64   `json:"floors"`
	ElevationGainMeters int64   `json:"elevationGainMeters"`
	SleepMinutes        int64   `json:"sleepMinutes"`
	SleepStartAt        int64   `json:"sleepStartAt"`
	SleepEndAt          int64   `json:"sleepEndAt"`
	HeartRateAvg        float64 `json:"heartRateAvg"`
	HeartRateMin        float64 `json:"heartRateMin"`
	HeartRateMax        float64 `json:"heartRateMax"`
	LastBPM             float64 `json:"lastBpm"`
	LastBPMAt           int64   `json:"lastBpmAt"`
	Source              string  `json:"source"`
	UpdatedAt           int64   `json:"updatedAt"`
}

// HeartRateSample represents a single timestamped BPM reading.
type HeartRateSample struct {
	BPM       float64 `json:"bpm"`
	Timestamp int64   `json:"timestamp"`
}

// HealthSyncInput captures a batch of daily totals and BPM readings posted by the watch.
type HealthSyncInput struct {
	Day                 string            `json:"day"`
	Steps               int64             `json:"steps"`
	Calories            int64             `json:"calories"`
	DistanceMeters      int64             `json:"distanceMeters"`
	Floors              int64             `json:"floors"`
	ElevationGainMeters int64             `json:"elevationGainMeters"`
	SleepMinutes        int64             `json:"sleepMinutes"`
	SleepStartAt        int64             `json:"sleepStartAt"`
	SleepEndAt          int64             `json:"sleepEndAt"`
	LastBPM             float64           `json:"lastBpm"`
	LastBPMAt           int64             `json:"lastBpmAt"`
	HeartRateSamples    []HeartRateSample `json:"heartRateSamples"`
	Source              string            `json:"source"`
}

const healthDailySelectCols = `day, steps, calories, distance_meters,
	floors, elevation_gain_meters, sleep_minutes, sleep_start_at, sleep_end_at,
	heart_rate_avg, heart_rate_min, heart_rate_max,
	last_bpm, last_bpm_at, source, updated_at`

func (s *Store) migrateHealth(ctx context.Context) error {
	const ddl = `
CREATE TABLE IF NOT EXISTS health_daily (
	day TEXT PRIMARY KEY,
	steps INTEGER NOT NULL DEFAULT 0,
	calories INTEGER NOT NULL DEFAULT 0,
	distance_meters INTEGER NOT NULL DEFAULT 0,
	floors INTEGER NOT NULL DEFAULT 0,
	elevation_gain_meters INTEGER NOT NULL DEFAULT 0,
	sleep_minutes INTEGER NOT NULL DEFAULT 0,
	sleep_start_at INTEGER NOT NULL DEFAULT 0,
	sleep_end_at INTEGER NOT NULL DEFAULT 0,
	heart_rate_avg REAL NOT NULL DEFAULT 0,
	heart_rate_min REAL NOT NULL DEFAULT 0,
	heart_rate_max REAL NOT NULL DEFAULT 0,
	last_bpm REAL NOT NULL DEFAULT 0,
	last_bpm_at INTEGER NOT NULL DEFAULT 0,
	source TEXT NOT NULL DEFAULT 'watch6',
	updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS health_samples (
	id INTEGER PRIMARY KEY AUTOINCREMENT,
	metric TEXT NOT NULL,
	value REAL NOT NULL,
	recorded_at INTEGER NOT NULL,
	day TEXT NOT NULL,
	UNIQUE(metric, recorded_at)
);

CREATE INDEX IF NOT EXISTS idx_health_samples_day ON health_samples (day, recorded_at DESC);
`
	if _, err := s.DB.ExecContext(ctx, ddl); err != nil {
		return fmt.Errorf("migrate health schema: %w", err)
	}
	// Backfill columns on databases created before sleep/floors telemetry was added.
	_, _ = s.DB.ExecContext(ctx, `ALTER TABLE health_daily ADD COLUMN floors INTEGER NOT NULL DEFAULT 0`)
	_, _ = s.DB.ExecContext(ctx, `ALTER TABLE health_daily ADD COLUMN elevation_gain_meters INTEGER NOT NULL DEFAULT 0`)
	_, _ = s.DB.ExecContext(ctx, `ALTER TABLE health_daily ADD COLUMN sleep_minutes INTEGER NOT NULL DEFAULT 0`)
	_, _ = s.DB.ExecContext(ctx, `ALTER TABLE health_daily ADD COLUMN sleep_start_at INTEGER NOT NULL DEFAULT 0`)
	_, _ = s.DB.ExecContext(ctx, `ALTER TABLE health_daily ADD COLUMN sleep_end_at INTEGER NOT NULL DEFAULT 0`)
	return nil
}

// SaveHealthSync upserts daily cumulative health totals and BPM samples in a single transaction.
func (s *Store) SaveHealthSync(ctx context.Context, input HealthSyncInput) (DailyHealthRecord, error) {
	now := time.Now().Unix()
	day := input.Day
	if day == "" {
		day = time.Now().Format("2006-01-02")
	}
	source := input.Source
	if source == "" {
		source = "watch6"
	}

	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return DailyHealthRecord{}, err
	}
	defer func() { _ = tx.Rollback() }()

	for _, smp := range input.HeartRateSamples {
		if smp.BPM <= 0 || smp.Timestamp <= 0 {
			continue
		}
		smpDay := time.Unix(smp.Timestamp, 0).Format("2006-01-02")
		if _, err := tx.ExecContext(
			ctx,
			`INSERT INTO health_samples (metric, value, recorded_at, day)
			 VALUES ('heart_rate', ?, ?, ?)
			 ON CONFLICT(metric, recorded_at) DO UPDATE SET
			   value = excluded.value,
			   day = excluded.day`,
			smp.BPM,
			smp.Timestamp,
			smpDay,
		); err != nil {
			return DailyHealthRecord{}, err
		}
	}

	if input.LastBPM > 0 && input.LastBPMAt > 0 {
		lastDay := time.Unix(input.LastBPMAt, 0).Format("2006-01-02")
		if _, err := tx.ExecContext(
			ctx,
			`INSERT INTO health_samples (metric, value, recorded_at, day)
			 VALUES ('heart_rate', ?, ?, ?)
			 ON CONFLICT(metric, recorded_at) DO NOTHING`,
			input.LastBPM,
			input.LastBPMAt,
			lastDay,
		); err != nil {
			return DailyHealthRecord{}, err
		}
	}

	var hrAvg, hrMin, hrMax sql.NullFloat64
	if err := tx.QueryRowContext(
		ctx,
		`SELECT AVG(value), MIN(value), MAX(value)
		 FROM health_samples
		 WHERE metric = 'heart_rate' AND day = ?`,
		day,
	).Scan(&hrAvg, &hrMin, &hrMax); err != nil {
		return DailyHealthRecord{}, err
	}

	var latestBPM float64
	var latestBPMAt int64
	err = tx.QueryRowContext(
		ctx,
		`SELECT value, recorded_at
		 FROM health_samples
		 WHERE metric = 'heart_rate' AND day = ?
		 ORDER BY recorded_at DESC
		 LIMIT 1`,
		day,
	).Scan(&latestBPM, &latestBPMAt)
	if err == sql.ErrNoRows {
		latestBPM = input.LastBPM
		latestBPMAt = input.LastBPMAt
	} else if err != nil {
		return DailyHealthRecord{}, err
	}

	avgVal := hrAvg.Float64
	minVal := hrMin.Float64
	maxVal := hrMax.Float64
	if !hrAvg.Valid && latestBPM > 0 {
		avgVal = latestBPM
		minVal = latestBPM
		maxVal = latestBPM
	}

	if _, err := tx.ExecContext(
		ctx,
		`INSERT INTO health_daily (
			day, steps, calories, distance_meters,
			floors, elevation_gain_meters, sleep_minutes, sleep_start_at, sleep_end_at,
			heart_rate_avg, heart_rate_min, heart_rate_max,
			last_bpm, last_bpm_at, source, updated_at
		) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(day) DO UPDATE SET
			steps = MAX(health_daily.steps, excluded.steps),
			calories = MAX(health_daily.calories, excluded.calories),
			distance_meters = MAX(health_daily.distance_meters, excluded.distance_meters),
			floors = MAX(health_daily.floors, excluded.floors),
			elevation_gain_meters = MAX(health_daily.elevation_gain_meters, excluded.elevation_gain_meters),
			sleep_minutes = MAX(health_daily.sleep_minutes, excluded.sleep_minutes),
			sleep_start_at = CASE
				WHEN excluded.sleep_start_at > 0 AND (health_daily.sleep_start_at = 0 OR excluded.sleep_start_at < health_daily.sleep_start_at)
				THEN excluded.sleep_start_at
				ELSE health_daily.sleep_start_at
			END,
			sleep_end_at = MAX(health_daily.sleep_end_at, excluded.sleep_end_at),
			heart_rate_avg = CASE WHEN excluded.heart_rate_avg > 0 THEN excluded.heart_rate_avg ELSE health_daily.heart_rate_avg END,
			heart_rate_min = CASE
				WHEN excluded.heart_rate_min > 0 AND (health_daily.heart_rate_min = 0 OR excluded.heart_rate_min < health_daily.heart_rate_min)
				THEN excluded.heart_rate_min
				ELSE health_daily.heart_rate_min
			END,
			heart_rate_max = MAX(health_daily.heart_rate_max, excluded.heart_rate_max),
			last_bpm = CASE WHEN excluded.last_bpm_at >= health_daily.last_bpm_at AND excluded.last_bpm > 0 THEN excluded.last_bpm ELSE health_daily.last_bpm END,
			last_bpm_at = MAX(health_daily.last_bpm_at, excluded.last_bpm_at),
			source = excluded.source,
			updated_at = excluded.updated_at`,
		day,
		maxInt64(0, input.Steps),
		maxInt64(0, input.Calories),
		maxInt64(0, input.DistanceMeters),
		maxInt64(0, input.Floors),
		maxInt64(0, input.ElevationGainMeters),
		maxInt64(0, input.SleepMinutes),
		maxInt64(0, input.SleepStartAt),
		maxInt64(0, input.SleepEndAt),
		avgVal,
		minVal,
		maxVal,
		latestBPM,
		latestBPMAt,
		source,
		now,
	); err != nil {
		return DailyHealthRecord{}, err
	}

	// Keep raw heart rate samples bounded to the last 30 days to protect VM disk footprint.
	cutoff := now - 30*24*3600
	_, _ = tx.ExecContext(ctx, `DELETE FROM health_samples WHERE recorded_at < ?`, cutoff)

	if err := tx.Commit(); err != nil {
		return DailyHealthRecord{}, err
	}
	return s.GetDailyHealth(ctx, day)
}

// GetDailyHealth returns the stored daily record for day (YYYY-MM-DD), or a zeroed record if absent.
func (s *Store) GetDailyHealth(ctx context.Context, day string) (DailyHealthRecord, error) {
	if day == "" {
		day = time.Now().Format("2006-01-02")
	}
	row := s.DB.QueryRowContext(
		ctx,
		`SELECT `+healthDailySelectCols+` FROM health_daily WHERE day = ?`,
		day,
	)
	rec, err := scanDailyHealth(row)
	if err == sql.ErrNoRows {
		return DailyHealthRecord{Day: day, Source: "watch6"}, nil
	}
	return rec, err
}

// ListDailyHealth returns up to limit recent daily summaries ordered newest-first.
func (s *Store) ListDailyHealth(ctx context.Context, limit int) ([]DailyHealthRecord, error) {
	if limit <= 0 {
		limit = 14
	}
	if limit > 90 {
		limit = 90
	}
	rows, err := s.DB.QueryContext(
		ctx,
		`SELECT `+healthDailySelectCols+` FROM health_daily ORDER BY day DESC LIMIT ?`,
		limit,
	)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var out []DailyHealthRecord
	for rows.Next() {
		rec, err := scanDailyHealth(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, rec)
	}
	return out, rows.Err()
}

func scanDailyHealth(scanner interface{ Scan(dest ...any) error }) (DailyHealthRecord, error) {
	var rec DailyHealthRecord
	err := scanner.Scan(
		&rec.Day,
		&rec.Steps,
		&rec.Calories,
		&rec.DistanceMeters,
		&rec.Floors,
		&rec.ElevationGainMeters,
		&rec.SleepMinutes,
		&rec.SleepStartAt,
		&rec.SleepEndAt,
		&rec.HeartRateAvg,
		&rec.HeartRateMin,
		&rec.HeartRateMax,
		&rec.LastBPM,
		&rec.LastBPMAt,
		&rec.Source,
		&rec.UpdatedAt,
	)
	return rec, err
}

// ListRecentHeartRateSamples returns up to limit recent BPM readings ordered oldest-to-newest for charting.
func (s *Store) ListRecentHeartRateSamples(ctx context.Context, limit int) ([]HeartRateSample, error) {
	if limit <= 0 {
		limit = 48
	}
	if limit > 200 {
		limit = 200
	}
	rows, err := s.DB.QueryContext(
		ctx,
		`SELECT value, recorded_at
		 FROM (
			SELECT value, recorded_at
			FROM health_samples
			WHERE metric = 'heart_rate'
			ORDER BY recorded_at DESC
			LIMIT ?
		 )
		 ORDER BY recorded_at ASC`,
		limit,
	)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var out []HeartRateSample
	for rows.Next() {
		var smp HeartRateSample
		if err := rows.Scan(&smp.BPM, &smp.Timestamp); err != nil {
			return nil, err
		}
		out = append(out, smp)
	}
	return out, rows.Err()
}

func maxInt64(a, b int64) int64 {
	if a > b {
		return a
	}
	return b
}
