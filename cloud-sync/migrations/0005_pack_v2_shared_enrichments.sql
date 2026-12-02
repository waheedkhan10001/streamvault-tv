-- Pack v2 shared high-confidence TMDB enrichments for delta sync across TVs (#38)
CREATE TABLE IF NOT EXISTS shared_enrichments (
  enrichment_key TEXT PRIMARY KEY,
  media_type TEXT NOT NULL,
  tmdb_id INTEGER NOT NULL,
  imdb_id TEXT,
  title TEXT,
  year INTEGER,
  rating REAL DEFAULT 0,
  vote_count INTEGER DEFAULT 0,
  rating_source TEXT DEFAULT 'T',
  certification TEXT,
  kids_ok INTEGER DEFAULT 0,
  genres_json TEXT,
  plot TEXT,
  cast_json TEXT,
  director TEXT,
  runtime_mins INTEGER DEFAULT 0,
  poster_path TEXT,
  backdrop_path TEXT,
  updated_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_shared_enrichments_upd ON shared_enrichments(updated_at);
