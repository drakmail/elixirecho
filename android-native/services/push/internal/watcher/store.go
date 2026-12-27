package watcher

import (
	"context"
	"database/sql"
	"net/url"
	"os"
	"path/filepath"

	_ "modernc.org/sqlite" // the driver, without CGO
)

// store keeps the subscriptions. The Python version has the same tables, so either can go on with
// the file of the other. The envelopes stay on disk until a signal needs one.
type store struct {
	db         *sql.DB
	conn       *sql.Conn
	statements []*sql.Stmt
	insert     *sql.Stmt
	expire     *sql.Stmt
	find       *sql.Stmt
	state      *sql.Stmt
}

const memory = ":memory:"

func openStore(path string) (_ *store, err error) {
	ctx := context.Background()
	name := memory
	if path != memory {
		file, err := os.OpenFile(path, os.O_RDWR|os.O_CREATE, 0o600)
		if err != nil {
			return nil, err
		}
		if err := file.Chmod(0o600); err != nil {
			file.Close()
			return nil, err
		}
		if err := file.Close(); err != nil {
			return nil, err
		}
		if path, err = filepath.Abs(path); err != nil {
			return nil, err
		}
		name = (&url.URL{Scheme: "file", Path: path}).String()
	}
	s := &store{}
	if s.db, err = sql.Open("sqlite", name); err != nil {
		return nil, err
	}
	defer func() {
		if err != nil {
			s.close()
		}
	}()
	// The settings and a database in memory belong to a single connection.
	s.db.SetMaxOpenConns(1)
	if s.conn, err = s.db.Conn(ctx); err != nil {
		return nil, err
	}
	// Version 1 had no confirmed addresses, so nothing in it can be used.
	if _, err = s.conn.ExecContext(ctx, `
		PRAGMA journal_mode = WAL;
		PRAGMA synchronous = NORMAL;
		PRAGMA secure_delete = ON;
		DROP TABLE IF EXISTS leases;
		DROP TABLE IF EXISTS grants;
		CREATE TABLE IF NOT EXISTS phones (
			owner TEXT PRIMARY KEY, revision INTEGER NOT NULL, expiry INTEGER NOT NULL,
			label TEXT, gateway TEXT, box TEXT, wake BLOB, pace INTEGER
		);
		CREATE INDEX IF NOT EXISTS expiry ON phones(expiry);
		CREATE TABLE IF NOT EXISTS state (name TEXT PRIMARY KEY, value INTEGER NOT NULL);
	`); err != nil {
		return nil, err
	}
	for query, into := range map[string]**sql.Stmt{
		"INSERT OR REPLACE INTO phones VALUES (?,?,?,?,?,?,?,?)": &s.insert,
		"DELETE FROM phones WHERE expiry<=?":                     &s.expire,
		"SELECT box FROM phones WHERE owner=?":                   &s.find,
		"INSERT OR REPLACE INTO state VALUES ('alive',?)":        &s.state,
	} {
		if *into, err = s.conn.PrepareContext(ctx, query); err != nil {
			return nil, err
		}
		s.statements = append(s.statements, *into)
	}
	return s, nil
}

func (s *store) close() error {
	for _, statement := range s.statements {
		statement.Close()
	}
	if s.conn != nil {
		s.conn.Close()
	}
	return s.db.Close()
}

type row struct {
	owner            string
	revision, expiry int64
	label, gateway   sql.NullString
	wake             []byte
	pace             sql.NullInt64
}

func (s *store) load(now int64, each func(*row) error) error {
	rows, err := s.conn.QueryContext(context.Background(),
		"SELECT owner,revision,expiry,label,gateway,wake,pace FROM phones WHERE expiry>?", now)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		r := &row{}
		err := rows.Scan(&r.owner, &r.revision, &r.expiry, &r.label, &r.gateway, &r.wake, &r.pace)
		if err != nil {
			return err
		}
		if err := each(r); err != nil {
			return err
		}
	}
	return rows.Err()
}

func (s *store) save(l *lease, box string) error {
	_, err := s.insert.Exec(l.owner.String(), l.revision, l.expiry, l.group.chat.label.String(),
		l.gateway.id, box, l.group.wake[:], l.pace)
	return err
}

// note keeps only the hash of an owner who has removed a subscription.
func (s *store) note(owner hash, revision, expiry int64) error {
	_, err := s.insert.Exec(owner.String(), revision, expiry, nil, nil, nil, nil, nil)
	return err
}

func (s *store) deleteExpired(now int64) error {
	_, err := s.expire.Exec(now)
	return err
}

func (s *store) box(owner hash) (box string, err error) {
	err = s.find.QueryRow(owner.String()).Scan(&box)
	return box, err
}

func (s *store) alive() (seconds int64, err error) {
	err = s.conn.QueryRowContext(context.Background(),
		"SELECT value FROM state WHERE name='alive'").Scan(&seconds)
	if err == sql.ErrNoRows {
		return 0, nil
	}
	return seconds, err
}

func (s *store) setAlive(seconds int64) error {
	_, err := s.state.Exec(seconds)
	return err
}

// checkpoint empties the write-ahead log. Labels of removed leases must not stay in it.
func (s *store) checkpoint() error {
	_, err := s.conn.ExecContext(context.Background(), "PRAGMA wal_checkpoint(TRUNCATE)")
	return err
}
