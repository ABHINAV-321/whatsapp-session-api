-- Run once in the Supabase SQL editor (or with psql using the service connection).
--
-- One table holds creds + every signal key for every session name.
-- RLS is enabled with NO policies: the Postgres service role / owner bypasses
-- RLS, while anon and authenticated have no grants at all. The API server must
-- only ever connect with the service connection string (never the anon key).

create table if not exists public.auth (
  session text not null,
  key     text not null,
  value   jsonb not null,
  primary key (session, key)
);

comment on table public.auth is
  'Baileys auth state. key = "creds" or "k:<signal type>:<id>". Values are JSON serialised with BufferJSON.replacer.';

alter table public.auth enable row level security;

-- Defence in depth: ensure no public role can read/write this table even if
-- RLS were later given permissive policies.
revoke all on table public.auth from public, anon, authenticated;

-- Deliberately NO create policy / NO select policy / etc.
-- Verify with: select policyname from pg_policies where tablename = 'auth';
