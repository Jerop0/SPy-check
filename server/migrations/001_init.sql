create table users (
  id            uuid primary key default gen_random_uuid(),
  email         text not null unique check (email = lower(email)),
  password_hash text not null,
  name          text not null,
  key_id        text,                       -- identifies the end-to-end key; the key itself never leaves the phone
  sync_seq      bigint not null default 0,
  created_at    timestamptz not null default now()
);

-- A sign-up becomes a user only after the emailed code is entered.
create table pending_registrations (
  email         text primary key,
  password_hash text not null,
  name          text not null,
  code_hash     text not null,
  attempts      int not null default 0,
  expires_at    timestamptz not null
);

create table email_codes (
  user_id    uuid not null references users on delete cascade,
  purpose    text not null check (purpose in ('reset', 'delete')),
  code_hash  text not null,
  attempts   int not null default 0,
  expires_at timestamptz not null,
  primary key (user_id, purpose)
);

-- One row per signed-in phone.
create table sessions (
  id              uuid primary key default gen_random_uuid(),
  user_id         uuid not null references users on delete cascade,
  token_hash      text not null unique,
  device_name     text not null,
  push_token      text,
  integrity_nonce text,
  created_at      timestamptz not null default now(),
  last_seen_at    timestamptz not null default now(),
  expires_at      timestamptz not null
);
create index on sessions (user_id);

-- The only security information that is ever shared with a family: no app names, no connections.
create table device_status (
  session_id uuid primary key references sessions on delete cascade,
  level      text not null check (level in ('OK', 'REVIEW', 'DANGER')),
  danger     int not null,
  review     int not null,
  monitoring boolean not null,
  scanned_at timestamptz not null,
  updated_at timestamptz not null default now()
);

create table backups (
  id          uuid primary key default gen_random_uuid(),
  user_id     uuid not null references users on delete cascade,
  key_id      text not null,
  device_name text not null,
  data        bytea not null,
  created_at  timestamptz not null default now()
);
create index on backups (user_id, created_at desc);

create table sync_items (
  user_id    uuid not null references users on delete cascade,
  collection text not null,
  item_id    text not null,
  seq        bigint not null,
  data       bytea,                          -- null marks a deleted item
  updated_at timestamptz not null default now(),
  primary key (user_id, collection, item_id)
);
create index on sync_items (user_id, seq);

create table families (
  id         uuid primary key default gen_random_uuid(),
  name       text not null,
  created_at timestamptz not null default now()
);

create table family_members (
  user_id   uuid primary key references users on delete cascade, -- one family per person
  family_id uuid not null references families on delete cascade,
  role      text not null check (role in ('owner', 'helper', 'member')),
  share     boolean not null default false,  -- only the member can turn this on
  joined_at timestamptz not null default now()
);
create index on family_members (family_id);
create unique index one_owner_per_family on family_members (family_id) where role = 'owner';

create table family_invites (
  id         uuid primary key default gen_random_uuid(),
  family_id  uuid not null references families on delete cascade,
  created_by uuid not null references users on delete cascade,
  email      text,
  role       text not null check (role in ('helper', 'member')),
  code_hash  text not null unique,
  created_at timestamptz not null default now(),
  expires_at timestamptz not null
);
create index on family_invites (family_id);

-- A helper asks to take over a family whose owner is gone.
create table claims (
  id              uuid primary key default gen_random_uuid(),
  family_id       uuid not null references families on delete cascade,
  claimant_id     uuid not null references users on delete cascade,
  reason          text not null default '',
  status          text not null default 'identity'
                  check (status in ('identity', 'waiting', 'approved', 'rejected', 'cancelled')),
  objection_until timestamptz,
  created_at      timestamptz not null default now(),
  decided_at      timestamptz
);
create unique index one_open_claim_per_family on claims (family_id) where status in ('identity', 'waiting');
create index on claims (claimant_id);

-- Only the result is kept. Documents and photos stay with Didit.
create table identity_checks (
  session_id text primary key,
  claim_id   uuid not null references claims on delete cascade,
  user_id    uuid not null references users on delete cascade,
  status     text not null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create index on identity_checks (claim_id);

create table notifications (
  id            uuid primary key default gen_random_uuid(),
  user_id       uuid not null references users on delete cascade,
  type          text not null,
  title         text not null,
  body          text not null,
  created_at    timestamptz not null default now(),
  read_at       timestamptz,
  push_pending  boolean not null default true,
  email_pending boolean not null default false,
  attempts      int not null default 0,
  retry_at      timestamptz not null default now()
);
create index on notifications (user_id, created_at desc);
create index on notifications (retry_at) where push_pending or email_pending;

create table subscriptions (
  purchase_token text primary key,
  user_id        uuid not null references users on delete cascade,
  product_id     text not null,
  state          text not null,
  auto_renewing  boolean not null,
  expires_at     timestamptz not null,
  replaced       boolean not null default false,
  updated_at     timestamptz not null default now()
);
create index on subscriptions (user_id);

create table webhook_events (
  id          text primary key,
  received_at timestamptz not null default now()
);

-- Work at other companies that must still happen after an account is gone.
create table cleanup_tasks (
  id       bigint generated always as identity primary key,
  kind     text not null check (kind in ('didit_delete', 'play_cancel')),
  ref      text not null,
  attempts int not null default 0,
  retry_at timestamptz not null default now()
);
