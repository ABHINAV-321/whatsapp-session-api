-- WA Bridge — Supabase setup
-- ==========================
-- Run this once in the Supabase SQL editor (or via migration). It is
-- idempotent: running it again does not drop data or duplicate objects.
--
-- Model: each signed-in user owns their scheduled messages. The phone
-- worker connects with the anon key + the user's own session (never the
-- service-role key), so Row Level Security scopes every read/write to the
-- owner. Queue claiming goes through SECURITY DEFINER RPCs that still
-- filter by auth.uid(), so a user can only ever claim/recover their own
-- rows, and claiming is race-safe (FOR UPDATE SKIP LOCKED).

-- gen_random_uuid() is built into Postgres 13+; pgcrypto is only a
-- belt-and-braces fallback for older setups and is harmless if present.
create extension if not exists pgcrypto;

-- ---------------------------------------------------------------------------
-- Single-account allowlist
-- ---------------------------------------------------------------------------
-- Only abhi.technophile@gmail.com may use this project/bridge. Keep in
-- sync with Prefs.ALLOWED_EMAIL (app) and ALLOWED_EMAIL (Node worker).
-- Layers: (1) auth trigger below rejects creating/updating to any other
-- email, (2) RLS policies require the JWT email to match, (3) claim /
-- recover RPCs re-check. Existing non-allowlisted users (created before
-- this ran) are blocked by (2)+(3); delete them in Authentication ->
-- Users to fully remove them.

create or replace function public.wa_bridge_email_allowed()
returns boolean
language sql
stable
set search_path = public
as $$
  select lower(coalesce(auth.jwt() ->> 'email', '')) = 'abhi.technophile@gmail.com';
$$;

revoke execute on function public.wa_bridge_email_allowed() from public, anon;
grant execute on function public.wa_bridge_email_allowed() to authenticated;

create or replace function public.wa_bridge_reject_disallowed_user()
returns trigger
language plpgsql
set search_path = public
as $$
begin
  if lower(coalesce(new.email, '')) <> 'abhi.technophile@gmail.com' then
    raise exception 'WA Bridge: this account is not allowlisted'
      using errcode = '42501';
  end if;
  return new;
end;
$$;

-- Trigger on auth.users: creating triggers there needs elevated rights.
-- In the Supabase SQL editor this normally works; if your role cannot,
-- the script still completes and layers (2)+(3) above remain enforced —
-- verify with: select tgname from pg_trigger where tgrelid = 'auth.users'::regclass;
do $$
begin
  drop trigger if exists wa_bridge_allowlist_insert on auth.users;
  create trigger wa_bridge_allowlist_insert
    before insert on auth.users
    for each row
    execute function public.wa_bridge_reject_disallowed_user();
  drop trigger if exists wa_bridge_allowlist_update on auth.users;
  create trigger wa_bridge_allowlist_update
    before update of email on auth.users
    for each row
    execute function public.wa_bridge_reject_disallowed_user();
exception
  when insufficient_privilege then
    raise notice 'WA Bridge: could not create auth.users allowlist trigger (insufficient privilege); RLS/RPC email checks still enforced';
end;
$$;

-- ---------------------------------------------------------------------------
-- Table
-- ---------------------------------------------------------------------------

create table if not exists public.scheduled_messages (
  id          uuid primary key default gen_random_uuid(),
  owner_id    uuid not null default auth.uid()
              references auth.users (id) on delete cascade,
  to_number   text not null
              check (char_length(to_number) between 7 and 20),
  body        text not null
              check (char_length(body) between 1 and 4096),
  send_at     timestamptz not null default now(),
  status      text not null default 'pending'
              check (status in ('pending', 'sending', 'sent', 'failed', 'expired', 'cancelled')),
  attempts    integer not null default 0
              check (attempts >= 0),
  last_error  text
              check (last_error is null or char_length(last_error) <= 1000),
  sent_at     timestamptz,
  created_at  timestamptz not null default now(),
  updated_at  timestamptz not null default now()
);

-- Claim path: due pending rows in send order.
create index if not exists scheduled_messages_status_send_at_idx
  on public.scheduled_messages (status, send_at);

-- Owner history / counts in the app.
create index if not exists scheduled_messages_owner_created_idx
  on public.scheduled_messages (owner_id, created_at desc);

comment on table public.scheduled_messages is
  'WA Bridge scheduled WhatsApp messages, one row per message, owned by the scheduling user.';
-- ---------------------------------------------------------------------------
-- API keys (server-to-server enqueue, e.g. bdap -> WA Bridge)
-- ---------------------------------------------------------------------------
-- A trusted backend (bdap on Vercel) cannot hold the phone user's session
-- and must never hold the service-role key. Instead it calls the
-- enqueue_message() RPC below with the public anon key + a dedicated API
-- key. Only the SHA-256 hash of that key is stored here; the plain key is
-- shown once at generation time (see README "Backend integration") and
-- lives only in the backend's server env. Revoke by setting revoked_at.
--
-- api_keys has RLS on and NO policies, and no grants to anon/authenticated:
-- nobody can read hashes or mint keys through the API. Rows are created
-- only from the SQL editor / a migration (postgres role).

create table if not exists public.api_keys (
  id           uuid primary key default gen_random_uuid(),
  label        text not null check (char_length(btrim(label)) between 1 and 80),
  -- Lowercase hex SHA-256 of the plain key (64 chars). Never the key itself.
  key_hash     text not null unique check (key_hash ~ '^[0-9a-f]{64}$'),
  created_at   timestamptz not null default now(),
  revoked_at   timestamptz,
  last_used_at timestamptz
);

alter table public.api_keys enable row level security;
revoke all on public.api_keys from public, anon, authenticated;

comment on table public.api_keys is
  'Hashed API keys for enqueue_message(). No API access; manage from SQL editor only.';

-- Columns the API path needs on the queue itself:
--   dedupe_key  caller-supplied idempotency key (bdap: notification id).
--               Retrying an enqueue with the same key returns the existing
--               row instead of queueing a second WhatsApp message.
--   api_key_id  which key queued the row (audit + per-key rate limits).
--               Null for rows added in the app / dashboard / SQL.
alter table public.scheduled_messages
  add column if not exists dedupe_key text
    check (dedupe_key is null or char_length(dedupe_key) between 1 and 200),
  add column if not exists api_key_id uuid;

do $$
begin
  alter table public.scheduled_messages
    add constraint scheduled_messages_api_key_id_fkey
    foreign key (api_key_id) references public.api_keys (id) on delete set null;
exception
  when duplicate_object then null;
end;
$$;

create unique index if not exists scheduled_messages_owner_dedupe_idx
  on public.scheduled_messages (owner_id, dedupe_key)
  where dedupe_key is not null;

create index if not exists scheduled_messages_api_key_created_idx
  on public.scheduled_messages (api_key_id, created_at desc)
  where api_key_id is not null;


-- ---------------------------------------------------------------------------
-- Row Level Security
-- ---------------------------------------------------------------------------
-- Why is the UPDATE policy not "cancel only"?
-- The same user session is used by (a) the app UI, which cancels and
-- retries messages, and (b) the phone worker, which must move its own
-- rows sending -> sent / failed / pending-retry and stamp sent_at and
-- last_error. There is no separate worker role (the service-role key must
-- never ship in the app), so a cancel-only UPDATE policy would break the
-- worker: it could claim rows but never record the outcome.
-- Instead, the policy allows updating your own rows, and the trigger
-- below restricts WHAT can change: message content and ownership are
-- immutable after insert, attempts can only move the way the queue
-- protocol moves them, sent_at can only be set on the sending -> sent
-- transition, and only valid status transitions are allowed. A user
-- therefore cannot rewrite a queued message, steal another user's row,
-- or fake a sent record for a message that was never claimed.

alter table public.scheduled_messages enable row level security;

drop policy if exists scheduled_messages_select_own on public.scheduled_messages;
create policy scheduled_messages_select_own
  on public.scheduled_messages
  for select
  to authenticated
  using (auth.uid() = owner_id and public.wa_bridge_email_allowed());

drop policy if exists scheduled_messages_insert_own on public.scheduled_messages;
create policy scheduled_messages_insert_own
  on public.scheduled_messages
  for insert
  to authenticated
  with check (
    auth.uid() = owner_id
    and public.wa_bridge_email_allowed()
    and status = 'pending'
    and attempts = 0
    and sent_at is null
  );

drop policy if exists scheduled_messages_update_own on public.scheduled_messages;
create policy scheduled_messages_update_own
  on public.scheduled_messages
  for update
  to authenticated
  using (auth.uid() = owner_id and public.wa_bridge_email_allowed())
  with check (auth.uid() = owner_id and public.wa_bridge_email_allowed());

-- Deleting a row the worker has claimed ('sending') would lose the send
-- record while the message still goes out, so that one status is excluded.
drop policy if exists scheduled_messages_delete_own on public.scheduled_messages;
create policy scheduled_messages_delete_own
  on public.scheduled_messages
  for delete
  to authenticated
  using (auth.uid() = owner_id and status <> 'sending'
         and public.wa_bridge_email_allowed());

-- Table privileges: RLS above is the real gate; anon gets nothing.
revoke all on public.scheduled_messages from public, anon;
grant select, insert, update, delete on public.scheduled_messages to authenticated;

-- ---------------------------------------------------------------------------
-- Update guard trigger (immutable fields + valid transitions)
-- ---------------------------------------------------------------------------
-- This trigger also fires for the SECURITY DEFINER RPCs below, so the
-- transitions they perform are explicitly part of the allowed set:
--   claim:   pending -> sending   (attempts + 1)
--   expire:  pending -> expired   (attempts unchanged)
--   recover: sending -> pending   (attempts unchanged)
-- Worker outcome writes:
--   sending -> sent / failed / pending-retry (attempts unchanged)
-- App writes:
--   pending -> cancelled
--   failed / expired / cancelled -> pending with attempts reset to 0
--     (client retry; send_at is in the past, so it is due immediately)

create or replace function public.enforce_scheduled_message_update()
returns trigger
language plpgsql
set search_path = public
as $$
begin
  -- Immutable identity and content. To change a message, delete and
  -- re-insert it; a claimed/queued row can never be silently rewritten.
  if new.id <> old.id
     or new.owner_id <> old.owner_id
     or new.to_number <> old.to_number
     or new.body <> old.body
     or new.send_at <> old.send_at
     or new.created_at <> old.created_at
     or new.dedupe_key is distinct from old.dedupe_key
     or new.api_key_id is distinct from old.api_key_id then
    raise exception 'scheduled_messages: id, owner_id, to_number, body, send_at, created_at, dedupe_key and api_key_id are immutable'
      using errcode = '42501';
  end if;

  -- Valid status transitions (same-status updates fall through to the
  -- attempts/sent_at checks below, which keep them harmless).
  if new.status <> old.status and not (
       (old.status = 'pending'   and new.status in ('sending', 'expired', 'cancelled'))
    or (old.status = 'sending'   and new.status in ('sent', 'failed', 'pending'))
    or (old.status = 'failed'    and new.status in ('pending', 'cancelled'))
    or (old.status = 'expired'   and new.status in ('pending', 'cancelled'))
    or (old.status = 'cancelled' and new.status = 'pending')
  ) then
    raise exception 'scheduled_messages: invalid status transition % -> %', old.status, new.status
      using errcode = '42501';
  end if;

  -- Attempts may only move with the queue protocol: +1 on claim, reset
  -- to 0 on a client retry back to pending, otherwise unchanged.
  if old.status = 'pending' and new.status = 'sending' then
    if new.attempts <> old.attempts + 1 then
      raise exception 'scheduled_messages: attempts must increment by exactly 1 on claim'
        using errcode = '42501';
    end if;
  elsif new.status = 'pending' and old.status in ('failed', 'expired', 'cancelled') then
    if new.attempts <> 0 then
      raise exception 'scheduled_messages: retry must reset attempts to 0'
        using errcode = '42501';
    end if;
  elsif new.attempts <> old.attempts then
    raise exception 'scheduled_messages: attempts cannot be changed directly'
      using errcode = '42501';
  end if;

  -- sent_at is stamped exactly once, on the sending -> sent transition,
  -- and can never be edited or cleared afterwards. 'sent' is terminal:
  -- the transition list above has no way out of it.
  if old.status = 'sending' and new.status = 'sent' then
    if new.sent_at is null then
      raise exception 'scheduled_messages: sent_at is required when marking sent'
        using errcode = '42501';
    end if;
  elsif new.sent_at is distinct from old.sent_at then
    raise exception 'scheduled_messages: sent_at can only be set when marking sent'
      using errcode = '42501';
  end if;

  new.updated_at := now();
  return new;
end;
$$;

drop trigger if exists scheduled_messages_enforce_update on public.scheduled_messages;
create trigger scheduled_messages_enforce_update
  before update on public.scheduled_messages
  for each row
  execute function public.enforce_scheduled_message_update();

-- ---------------------------------------------------------------------------
-- RPC: claim_due_messages
-- ---------------------------------------------------------------------------
-- Atomically, for the calling user only:
--   1. Expire own pending rows older than max_age (they were scheduled so
--      long ago that sending now would be wrong; the app can retry them).
--   2. Claim up to `batch` due pending rows (send_at <= now), oldest
--      first, moving them to 'sending' with attempts + 1.
-- SKIP LOCKED makes concurrent claims (e.g. two phones signed in as the
-- same user) safe: each row is claimed by exactly one caller.

create or replace function public.claim_due_messages(
  batch integer default 5,
  max_age interval default interval '24 hours'
)
returns setof public.scheduled_messages
language plpgsql
security definer
set search_path = public
as $$
declare
  v_uid uuid := auth.uid();
  v_batch integer := least(greatest(coalesce(batch, 5), 1), 50);
  v_max_age interval := coalesce(max_age, interval '24 hours');
begin
  if v_uid is null then
    raise exception 'claim_due_messages: authentication required'
      using errcode = '42501';
  end if;
  if not public.wa_bridge_email_allowed() then
    raise exception 'claim_due_messages: account not allowlisted'
      using errcode = '42501';
  end if;
  if v_max_age <= interval '0 seconds' then
    raise exception 'claim_due_messages: max_age must be positive'
      using errcode = '22023';
  end if;

  update public.scheduled_messages
     set status = 'expired',
         last_error = coalesce(last_error, 'expired: older than max age')
   where owner_id = v_uid
     and status = 'pending'
     and send_at < now() - v_max_age;

  return query
  with claimed as (
    select m.id
      from public.scheduled_messages m
     where m.owner_id = v_uid
       and m.status = 'pending'
       and m.send_at <= now()
     order by m.send_at asc, m.created_at asc
     limit v_batch
     for update skip locked
  )
  update public.scheduled_messages m
     set status = 'sending',
         attempts = m.attempts + 1
    from claimed
   where m.id = claimed.id
  returning m.*;
end;
$$;

revoke execute on function public.claim_due_messages(integer, interval) from public, anon;
grant execute on function public.claim_due_messages(integer, interval) to authenticated;

-- ---------------------------------------------------------------------------
-- RPC: recover_stuck_messages
-- ---------------------------------------------------------------------------
-- A worker that dies mid-send leaves rows in 'sending'. This returns the
-- caller's own rows that have been 'sending' for longer than
-- stuck_minutes (updated_at is stamped by the trigger at claim time)
-- back to 'pending' so they can be claimed again. Attempts are left
-- as-is: the interrupted attempt counts, which bounds crash-loop resends.
-- Returns how many rows were recovered.

create or replace function public.recover_stuck_messages(
  stuck_minutes integer default 10
)
returns integer
language plpgsql
security definer
set search_path = public
as $$
declare
  v_uid uuid := auth.uid();
  v_minutes integer := least(greatest(coalesce(stuck_minutes, 10), 1), 24 * 60);
  v_recovered integer;
begin
  if v_uid is null then
    raise exception 'recover_stuck_messages: authentication required'
      using errcode = '42501';
  end if;
  if not public.wa_bridge_email_allowed() then
    raise exception 'recover_stuck_messages: account not allowlisted'
      using errcode = '42501';
  end if;

  update public.scheduled_messages
     set status = 'pending',
         last_error = coalesce(last_error, 'recovered: stuck in sending')
   where owner_id = v_uid
     and status = 'sending'
     and updated_at < now() - make_interval(mins => v_minutes);

  get diagnostics v_recovered = row_count;
  return v_recovered;
end;
$$;

revoke execute on function public.recover_stuck_messages(integer) from public, anon;
grant execute on function public.recover_stuck_messages(integer) to authenticated;

-- ---------------------------------------------------------------------------
-- Realtime (optional but used by the worker to wake up on new inserts;
-- the worker also polls every 30s, so this is a latency optimisation).
-- RLS applies to realtime delivery, so a user only receives their own
-- rows. Adding a table that is already in the publication raises
-- duplicate_object, which is swallowed to keep this script idempotent.
-- ---------------------------------------------------------------------------

do $$
begin
  alter publication supabase_realtime add table public.scheduled_messages;
exception
  when duplicate_object then null;
  when undefined_object then null; -- publication missing (non-Supabase Postgres)
end;
$$;

-- ---------------------------------------------------------------------------
-- RPC: enqueue_message (the ONLY anon-callable function)
-- ---------------------------------------------------------------------------
-- Server-to-server enqueue for a trusted backend (bdap). Callable with the
-- anon key, but useless without a valid, unrevoked API key: the key's
-- SHA-256 hash must match public.api_keys. The row is owned by the single
-- allowlisted account (looked up in auth.users by email), so the phone
-- worker claims it exactly like a message scheduled in the app.
--
--   POST {SUPABASE_URL}/rest/v1/rpc/enqueue_message
--   apikey: <anon key>   Authorization: Bearer <anon key>
--   {"api_key":"wab_...","to_number":"919876543210","body":"...",
--    "send_at":"2026-12-23T10:00:00+05:30","dedupe_key":"bdap-notification:<uuid>"}
--   -> [{"id":"<uuid>","deduped":false}]   (deduped=true on an idempotent retry)
--
-- Guards: number must be 8-15 digits (country code, no '+'), body 1-1000
-- chars, send_at within [now-5min, now+30d], and rate limits per key
-- (30/min, 500/day), per recipient (20/day) and max 500 pending+sending
-- rows for the owner. A dedupe retry is answered before rate limits, so a
-- backend retrying after a timeout never trips them and never double-sends.

create or replace function public.enqueue_message(
  api_key text,
  to_number text,
  body text,
  send_at timestamptz default now(),
  dedupe_key text default null
)
returns table (id uuid, deduped boolean)
language plpgsql
security definer
set search_path = public
as $$
declare
  v_key      text := coalesce(api_key, '');
  v_number   text := regexp_replace(coalesce(to_number, ''), '[^0-9]', '', 'g');
  v_body     text := btrim(coalesce(body, ''));
  v_send_at  timestamptz := coalesce(send_at, now());
  v_dedupe   text := nullif(btrim(coalesce(dedupe_key, '')), '');
  v_key_id   uuid;
  v_owner    uuid;
  v_existing uuid;
  v_new_id   uuid;
begin
  -- Authenticate the API key. One generic error for unknown/revoked/short
  -- keys so callers cannot probe which keys exist.
  if char_length(v_key) < 20 or char_length(v_key) > 200 then
    raise exception 'enqueue_message: invalid api key' using errcode = '42501';
  end if;
  select k.id into v_key_id
    from public.api_keys k
   where k.key_hash = encode(sha256(convert_to(v_key, 'UTF8')), 'hex')
     and k.revoked_at is null;
  if v_key_id is null then
    raise exception 'enqueue_message: invalid api key' using errcode = '42501';
  end if;

  -- Serialize enqueues per key so the rate-limit counts below are exact
  -- even when the backend fires several requests at once.
  perform pg_advisory_xact_lock(hashtext('enqueue_message:' || v_key_id::text));

  -- Validate payload.
  if coalesce(to_number, '') !~ '^\+?[0-9 ()-]{7,20}$'
     or v_number !~ '^[1-9][0-9]{7,14}$' then
    raise exception 'enqueue_message: to_number must be 8-15 digits with country code, no +' using errcode = '22023';
  end if;
  if char_length(v_body) < 1 or char_length(v_body) > 1000 then
    raise exception 'enqueue_message: body must be 1-1000 characters' using errcode = '22023';
  end if;
  if v_send_at < now() - interval '5 minutes' or v_send_at > now() + interval '30 days' then
    raise exception 'enqueue_message: send_at must be within the next 30 days' using errcode = '22023';
  end if;
  if v_dedupe is not null and char_length(v_dedupe) > 200 then
    raise exception 'enqueue_message: dedupe_key too long' using errcode = '22023';
  end if;
  -- A send_at a few seconds in the past (clock skew) just means "now".
  v_send_at := greatest(v_send_at, now());

  -- Owner = the single allowlisted account. It must have signed in once
  -- (Google login in the app) for the auth.users row to exist.
  select u.id into v_owner
    from auth.users u
   where lower(u.email) = 'abhi.technophile@gmail.com'
   limit 1;
  if v_owner is null then
    raise exception 'enqueue_message: allowlisted account has not signed in yet' using errcode = '42501';
  end if;

  -- Idempotent retry: same dedupe_key -> hand back the existing row.
  if v_dedupe is not null then
    select m.id into v_existing
      from public.scheduled_messages m
     where m.owner_id = v_owner and m.dedupe_key = v_dedupe;
    if v_existing is not null then
      update public.api_keys set last_used_at = now() where api_keys.id = v_key_id;
      return query select v_existing, true;
      return;
    end if;
  end if;

  -- Rate limits (anti-spam / runaway-backend backstop; the phone also
  -- paces sends and has its own daily cap).
  if (select count(*) from public.scheduled_messages m
       where m.api_key_id = v_key_id and m.created_at > now() - interval '1 minute') >= 30 then
    raise exception 'enqueue_message: rate limit (30/minute per key)' using errcode = '54000';
  end if;
  if (select count(*) from public.scheduled_messages m
       where m.api_key_id = v_key_id and m.created_at > now() - interval '1 day') >= 500 then
    raise exception 'enqueue_message: rate limit (500/day per key)' using errcode = '54000';
  end if;
  if (select count(*) from public.scheduled_messages m
       where m.owner_id = v_owner and m.to_number = v_number
         and m.created_at > now() - interval '1 day') >= 20 then
    raise exception 'enqueue_message: rate limit (20/day per recipient)' using errcode = '54000';
  end if;
  if (select count(*) from public.scheduled_messages m
       where m.owner_id = v_owner and m.status in ('pending', 'sending')) >= 500 then
    raise exception 'enqueue_message: queue full (500 pending)' using errcode = '54000';
  end if;

  insert into public.scheduled_messages
    (owner_id, to_number, body, send_at, status, dedupe_key, api_key_id)
  values
    (v_owner, v_number, v_body, v_send_at, 'pending', v_dedupe, v_key_id)
  on conflict (owner_id, dedupe_key) where dedupe_key is not null do nothing
  returning scheduled_messages.id into v_new_id;

  if v_new_id is null then
    -- Lost a race with an identical dedupe_key: return the winner's row.
    select m.id into v_existing
      from public.scheduled_messages m
     where m.owner_id = v_owner and m.dedupe_key = v_dedupe;
    update public.api_keys set last_used_at = now() where api_keys.id = v_key_id;
    return query select v_existing, true;
    return;
  end if;

  update public.api_keys set last_used_at = now() where api_keys.id = v_key_id;
  return query select v_new_id, false;
end;
$$;

-- Anon may execute ONLY this RPC (and still needs a valid API key).
-- No table access for anon anywhere: scheduled_messages and api_keys
-- grants above stay revoked.
revoke execute on function public.enqueue_message(text, text, text, timestamptz, text) from public, authenticated;
grant execute on function public.enqueue_message(text, text, text, timestamptz, text) to anon;
