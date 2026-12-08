-- S-5 spike: ARCH 付録 C の一部(meta / member / device / item_version / change_log)
CREATE TABLE meta (
  id             INTEGER PRIMARY KEY CHECK (id = 1),
  schema_version INTEGER NOT NULL,
  server_id      TEXT    NOT NULL,
  proto_version  INTEGER NOT NULL,
  age_recipient  TEXT
) STRICT;

CREATE TABLE member (
  id                  TEXT PRIMARY KEY,
  role                TEXT NOT NULL,
  personal_pk         BLOB NOT NULL,
  account_auth_pk     BLOB NOT NULL,
  kdf_salt            BLOB NOT NULL,
  kdf_params          TEXT NOT NULL,
  e_wrap_personal_sk  BLOB NOT NULL,
  approval_sig        BLOB,
  created_at          INTEGER NOT NULL,
  status              TEXT NOT NULL
) STRICT;

CREATE TABLE device (
  id         TEXT PRIMARY KEY,
  member_id  TEXT NOT NULL REFERENCES member(id),
  sign_pk    BLOB NOT NULL,
  name       TEXT NOT NULL,
  status     TEXT NOT NULL CHECK (status IN ('active','revoked')),
  last_seen  INTEGER
) STRICT;

CREATE TABLE item_version (
  vault_id      TEXT    NOT NULL,
  item_id       TEXT    NOT NULL,
  version       INTEGER NOT NULL,
  seq           INTEGER NOT NULL,
  blob          BLOB    NOT NULL,
  deleted       INTEGER NOT NULL DEFAULT 0,
  author_member TEXT    NOT NULL,
  created_at    INTEGER NOT NULL,
  PRIMARY KEY (vault_id, item_id, version)
) STRICT;

CREATE TABLE change_log (
  seq      INTEGER PRIMARY KEY AUTOINCREMENT,
  vault_id TEXT NOT NULL,
  kind     TEXT NOT NULL,
  ref      TEXT NOT NULL
) STRICT;
