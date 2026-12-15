package indexsync

import (
	"context"
	"errors"
	"sync/atomic"

	"cloud.google.com/go/firestore"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"
)

// FirestoreStore is the production Store: items/{id}, boards/{project},
// sys/git (spec §2.5). All writes are by the backend (Admin SDK).
type FirestoreStore struct {
	Client *firestore.Client

	writes atomic.Int64
	reads  atomic.Int64
}

// Writes and Reads count documents written and read through this store
// (the proof checks the backend's own pushes cost 0 of each).
func (f *FirestoreStore) Writes() int64 { return f.writes.Load() }
func (f *FirestoreStore) Reads() int64  { return f.reads.Load() }

type gitDoc struct {
	HeadSHA       string   `firestore:"head_sha"`
	PendingConfig []string `firestore:"pending_config,omitempty"`
}

type boardDoc struct {
	Rows   []BoardRow     `firestore:"rows"`
	Counts map[string]int `firestore:"counts"`
}

func notFound(err error) bool { return status.Code(err) == codes.NotFound }

func (f *FirestoreStore) Head(ctx context.Context) (string, error) {
	f.reads.Add(1)
	snap, err := f.Client.Doc("sys/git").Get(ctx)
	if notFound(err) {
		return "", nil
	}
	if err != nil {
		return "", err
	}
	var g gitDoc
	if err := snap.DataTo(&g); err != nil {
		return "", err
	}
	return g.HeadSHA, nil
}

// maxTxnItemWrites keeps a project's transaction under Firestore's 500
// writes per commit [V: https://firebase.google.com/docs/firestore/quotas];
// larger changes (a rebuild) write item docs first, outside the transaction.
const maxTxnItemWrites = 400

func (f *FirestoreStore) Apply(ctx context.Context, u Update) error {
	changes := splitByProject(u)
	if u.FullRebuild {
		if err := f.prepareRebuild(ctx, u, changes); err != nil {
			return err
		}
	}
	for project, c := range changes {
		if err := f.applyProject(ctx, project, c, u.FullRebuild); err != nil {
			return err
		}
	}
	// Head last: a crash before this leaves the old head, and the next
	// catch-up redoes the (idempotent) writes above.
	upd := []firestore.Update{{Path: "head_sha", Value: u.Head}}
	if len(u.PendingConfig) > 0 {
		vals := make([]any, len(u.PendingConfig))
		for i, p := range u.PendingConfig {
			vals[i] = p
		}
		upd = append(upd, firestore.Update{Path: "pending_config", Value: firestore.ArrayUnion(vals...)})
	}
	f.writes.Add(1)
	_, err := f.Client.Doc("sys/git").Update(ctx, upd)
	if notFound(err) {
		_, err = f.Client.Doc("sys/git").Set(ctx, gitDoc{HeadSHA: u.Head, PendingConfig: u.PendingConfig})
	}
	return err
}

// prepareRebuild deletes item docs that are no longer in git and makes sure
// every existing board is rewritten.
func (f *FirestoreStore) prepareRebuild(ctx context.Context, u Update, changes map[string]*projectChange) error {
	keep := map[string]bool{}
	for _, d := range u.Upserts {
		keep[DocKey(d.Project, d.ID)] = true
	}
	refs, err := f.Client.Collection("items").DocumentRefs(ctx).GetAll()
	if err != nil {
		return err
	}
	for _, r := range refs {
		if !keep[r.ID] {
			f.writes.Add(1)
			if _, err := r.Delete(ctx); err != nil {
				return err
			}
		}
	}
	boards, err := f.Client.Collection("boards").DocumentRefs(ctx).GetAll()
	if err != nil {
		return err
	}
	for _, b := range boards {
		if changes[b.ID] == nil {
			changes[b.ID] = &projectChange{}
		}
	}
	return nil
}

func (f *FirestoreStore) writeItems(set func(*firestore.DocumentRef, any) error, del func(*firestore.DocumentRef) error, project string, c *projectChange) error {
	for _, id := range c.deletes {
		f.writes.Add(1)
		if err := del(f.Client.Collection("items").Doc(DocKey(project, id))); err != nil {
			return err
		}
	}
	for _, d := range c.upserts {
		f.writes.Add(1)
		if err := set(f.Client.Collection("items").Doc(DocKey(d.Project, d.ID)), d); err != nil {
			return err
		}
	}
	return nil
}

func (f *FirestoreStore) applyProject(ctx context.Context, project string, c *projectChange, replace bool) error {
	big := len(c.upserts)+len(c.deletes) > maxTxnItemWrites
	if big {
		err := f.writeItems(
			func(r *firestore.DocumentRef, v any) error { _, err := r.Set(ctx, v); return err },
			func(r *firestore.DocumentRef) error { _, err := r.Delete(ctx); return err },
			project, c)
		if err != nil {
			return err
		}
	}
	board := f.Client.Collection("boards").Doc(project)
	return f.Client.RunTransaction(ctx, func(ctx context.Context, tx *firestore.Transaction) error {
		f.reads.Add(1)
		var old boardDoc
		snap, err := tx.Get(board)
		switch {
		case notFound(err):
		case err != nil:
			return err
		default:
			if err := snap.DataTo(&old); err != nil {
				return errors.Join(errors.New("boards/"+project+" does not decode"), err)
			}
		}
		rows := mergeRows(old.Rows, c, replace)
		if !big {
			err := f.writeItems(
				func(r *firestore.DocumentRef, v any) error { return tx.Set(r, v) },
				func(r *firestore.DocumentRef) error { return tx.Delete(r) },
				project, c)
			if err != nil {
				return err
			}
		}
		f.writes.Add(1)
		return tx.Set(board, boardDoc{Rows: rows, Counts: countStates(rows)})
	})
}
