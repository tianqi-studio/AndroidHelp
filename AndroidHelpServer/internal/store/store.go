// Package store 封装 SQLite 持久化（纯 Go 驱动 modernc.org/sqlite，免 cgo）。
package store

import (
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"path/filepath"
	"time"

	_ "modernc.org/sqlite"
)

// Store 是 SQLite 存储句柄。
type Store struct {
	db   *sql.DB
	path string
}

// Session 控制台登录会话。
type Session struct {
	ID         string
	CreatedAt  int64
	ExpiresAt  int64
	LastSeenAt int64
	IP         string
}

// DeviceRecord 设备历史记录（last online 等）。
type DeviceRecord struct {
	ID           string
	InfoJSON     string
	RemoteAddr   string
	ConnectedAt  int64
	LastSeenAt   int64
	LastOnlineAt int64
	Online       bool
}

// OpLog 操作日志条目。
type OpLog struct {
	ID         int64  `json:"id"`
	TS         int64  `json:"ts"`
	Action     string `json:"action"`
	DeviceID   string `json:"deviceId"`
	DeviceName string `json:"deviceName"`
	Result     string `json:"result"`
	Detail     string `json:"detail"`
}

// Open 打开（必要时创建）SQLite 数据库文件并完成建表。
func Open(path string) (*Store, error) {
	dsn := "file:" + filepath.ToSlash(path) +
		"?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)&_pragma=synchronous(NORMAL)&_pragma=foreign_keys(1)"
	db, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, fmt.Errorf("打开数据库失败: %w", err)
	}
	// 单连接串行访问，避免 SQLITE_BUSY；本应用写入频率低，足够用。
	db.SetMaxOpenConns(1)
	if err := db.Ping(); err != nil {
		_ = db.Close()
		return nil, fmt.Errorf("连接数据库失败: %w", err)
	}
	s := &Store{db: db, path: path}
	if err := s.migrate(); err != nil {
		_ = db.Close()
		return nil, err
	}
	return s, nil
}

// Close 关闭数据库。
func (s *Store) Close() error {
	if s == nil || s.db == nil {
		return nil
	}
	return s.db.Close()
}

// Path 返回数据库文件路径。
func (s *Store) Path() string { return s.path }

func (s *Store) migrate() error {
	stmts := []string{
		`CREATE TABLE IF NOT EXISTS kv (
			key TEXT PRIMARY KEY,
			value TEXT NOT NULL
		)`,
		`CREATE TABLE IF NOT EXISTS sessions (
			id TEXT PRIMARY KEY,
			created_at INTEGER NOT NULL,
			expires_at INTEGER NOT NULL,
			last_seen_at INTEGER NOT NULL,
			ip TEXT NOT NULL DEFAULT ''
		)`,
		`CREATE TABLE IF NOT EXISTS devices (
			id TEXT PRIMARY KEY,
			info_json TEXT NOT NULL,
			remote_addr TEXT NOT NULL DEFAULT '',
			connected_at INTEGER NOT NULL DEFAULT 0,
			last_seen_at INTEGER NOT NULL DEFAULT 0,
			last_online_at INTEGER NOT NULL DEFAULT 0,
			online INTEGER NOT NULL DEFAULT 0
		)`,
		`CREATE TABLE IF NOT EXISTS op_logs (
			id INTEGER PRIMARY KEY AUTOINCREMENT,
			ts INTEGER NOT NULL,
			action TEXT NOT NULL,
			device_id TEXT NOT NULL DEFAULT '',
			device_name TEXT NOT NULL DEFAULT '',
			result TEXT NOT NULL DEFAULT '',
			detail TEXT NOT NULL DEFAULT ''
		)`,
		`CREATE INDEX IF NOT EXISTS idx_op_logs_ts ON op_logs(ts DESC)`,
		`CREATE INDEX IF NOT EXISTS idx_op_logs_device ON op_logs(device_id)`,
		`CREATE INDEX IF NOT EXISTS idx_op_logs_action ON op_logs(action)`,
	}
	for _, st := range stmts {
		if _, err := s.db.Exec(st); err != nil {
			return fmt.Errorf("初始化数据库表失败: %w", err)
		}
	}
	return nil
}

// ---------------------------------------------------------------------------
// KV（设置项 / 密码哈希 / 设备 Token）
// ---------------------------------------------------------------------------

// GetKV 读取键值；不存在返回 ("", false, nil)。
func (s *Store) GetKV(key string) (string, bool, error) {
	var v string
	err := s.db.QueryRow(`SELECT value FROM kv WHERE key = ?`, key).Scan(&v)
	if errors.Is(err, sql.ErrNoRows) {
		return "", false, nil
	}
	if err != nil {
		return "", false, err
	}
	return v, true, nil
}

// SetKV 写入键值。
func (s *Store) SetKV(key, value string) error {
	_, err := s.db.Exec(`INSERT INTO kv(key, value) VALUES(?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value`, key, value)
	return err
}

// ---------------------------------------------------------------------------
// 会话
// ---------------------------------------------------------------------------

// CreateSession 新建会话。
func (s *Store) CreateSession(sess Session) error {
	_, err := s.db.Exec(`INSERT INTO sessions(id, created_at, expires_at, last_seen_at, ip) VALUES(?,?,?,?,?)`,
		sess.ID, sess.CreatedAt, sess.ExpiresAt, sess.LastSeenAt, sess.IP)
	return err
}

// GetSession 查询会话；不存在返回 (nil, nil)。
func (s *Store) GetSession(id string) (*Session, error) {
	var sess Session
	err := s.db.QueryRow(`SELECT id, created_at, expires_at, last_seen_at, ip FROM sessions WHERE id = ?`, id).
		Scan(&sess.ID, &sess.CreatedAt, &sess.ExpiresAt, &sess.LastSeenAt, &sess.IP)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return &sess, nil
}

// TouchSession 更新会话最近活跃时间。
func (s *Store) TouchSession(id string, lastSeenAt int64) error {
	_, err := s.db.Exec(`UPDATE sessions SET last_seen_at = ? WHERE id = ?`, lastSeenAt, id)
	return err
}

// DeleteSession 删除会话。
func (s *Store) DeleteSession(id string) error {
	_, err := s.db.Exec(`DELETE FROM sessions WHERE id = ?`, id)
	return err
}

// DeleteOtherSessions 删除除 keepID 之外的全部会话（改密码后使其它会话失效）。
func (s *Store) DeleteOtherSessions(keepID string) error {
	_, err := s.db.Exec(`DELETE FROM sessions WHERE id <> ?`, keepID)
	return err
}

// DeleteAllSessions 删除全部会话。
func (s *Store) DeleteAllSessions() error {
	_, err := s.db.Exec(`DELETE FROM sessions`)
	return err
}

// DeleteExpiredSessions 清理已过期会话。
func (s *Store) DeleteExpiredSessions(now int64) error {
	_, err := s.db.Exec(`DELETE FROM sessions WHERE expires_at <= ?`, now)
	return err
}

// ---------------------------------------------------------------------------
// 设备历史记录
// ---------------------------------------------------------------------------

// SaveDevice 插入或更新设备记录（在线状态）。
func (s *Store) SaveDevice(rec DeviceRecord) error {
	online := 0
	if rec.Online {
		online = 1
	}
	_, err := s.db.Exec(`INSERT INTO devices(id, info_json, remote_addr, connected_at, last_seen_at, last_online_at, online)
		VALUES(?,?,?,?,?,?,?)
		ON CONFLICT(id) DO UPDATE SET
			info_json = excluded.info_json,
			remote_addr = excluded.remote_addr,
			connected_at = CASE WHEN excluded.online = 1 THEN excluded.connected_at ELSE devices.connected_at END,
			last_seen_at = excluded.last_seen_at,
			last_online_at = excluded.last_online_at,
			online = excluded.online`,
		rec.ID, rec.InfoJSON, rec.RemoteAddr, rec.ConnectedAt, rec.LastSeenAt, rec.LastOnlineAt, online)
	return err
}

// SetDeviceOffline 标记设备离线并更新最后在线时间。
func (s *Store) SetDeviceOffline(id string, lastSeenAt, lastOnlineAt int64) error {
	_, err := s.db.Exec(`UPDATE devices SET online = 0, last_seen_at = ?, last_online_at = ? WHERE id = ?`, lastSeenAt, lastOnlineAt, id)
	return err
}

// ResetAllOnline 服务启动时把所有设备置为离线（上次运行遗留状态）。
func (s *Store) ResetAllOnline() error {
	_, err := s.db.Exec(`UPDATE devices SET online = 0`)
	return err
}

// LoadDevices 读取所有设备历史记录。
func (s *Store) LoadDevices() ([]DeviceRecord, error) {
	rows, err := s.db.Query(`SELECT id, info_json, remote_addr, connected_at, last_seen_at, last_online_at, online FROM devices ORDER BY last_online_at DESC`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []DeviceRecord
	for rows.Next() {
		var r DeviceRecord
		var online int
		if err := rows.Scan(&r.ID, &r.InfoJSON, &r.RemoteAddr, &r.ConnectedAt, &r.LastSeenAt, &r.LastOnlineAt, &online); err != nil {
			return nil, err
		}
		r.Online = online != 0
		out = append(out, r)
	}
	return out, rows.Err()
}

// ---------------------------------------------------------------------------
// 操作日志
// ---------------------------------------------------------------------------

// AddLog 写入一条操作日志，返回自增 id。
func (s *Store) AddLog(e OpLog) (int64, error) {
	if e.TS == 0 {
		e.TS = time.Now().UnixMilli()
	}
	res, err := s.db.Exec(`INSERT INTO op_logs(ts, action, device_id, device_name, result, detail) VALUES(?,?,?,?,?,?)`,
		e.TS, e.Action, e.DeviceID, e.DeviceName, e.Result, e.Detail)
	if err != nil {
		return 0, err
	}
	return res.LastInsertId()
}

// QueryLogs 查询操作日志（按时间倒序），deviceID / action 为空表示不过滤。
func (s *Store) QueryLogs(limit int, deviceID, action string) ([]OpLog, error) {
	if limit <= 0 || limit > 1000 {
		limit = 200
	}
	q := `SELECT id, ts, action, device_id, device_name, result, detail FROM op_logs WHERE 1=1`
	var args []any
	if deviceID != "" {
		q += ` AND device_id = ?`
		args = append(args, deviceID)
	}
	if action != "" {
		q += ` AND action = ?`
		args = append(args, action)
	}
	q += ` ORDER BY id DESC LIMIT ?`
	args = append(args, limit)
	rows, err := s.db.Query(q, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []OpLog{}
	for rows.Next() {
		var e OpLog
		if err := rows.Scan(&e.ID, &e.TS, &e.Action, &e.DeviceID, &e.DeviceName, &e.Result, &e.Detail); err != nil {
			return nil, err
		}
		out = append(out, e)
	}
	return out, rows.Err()
}

// Prune 清理旧的已过期会话与超过 180 天的操作日志，返回清理数量说明。
func (s *Store) Prune(now time.Time) {
	_, _ = s.db.Exec(`DELETE FROM sessions WHERE expires_at <= ?`, now.UnixMilli())
	_, _ = s.db.Exec(`DELETE FROM op_logs WHERE ts < ?`, now.AddDate(0, 0, -180).UnixMilli())
}

// FormatDeviceInfo 供调试：把 DeviceInfo 序列化为 JSON 字符串。
func FormatDeviceInfo(v any) string {
	b, err := json.Marshal(v)
	if err != nil {
		return "{}"
	}
	return string(b)
}
