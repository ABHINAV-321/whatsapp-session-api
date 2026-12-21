-- ============================================================
-- Phase 0: Supabase Schema & Security Hardening
-- Idempotent / re-runnable: uses "if not exists / drop if exists / create or replace"
-- ============================================================

-- ------------------------------------------------------------
-- 1. Table (idempotent: create if not exists)
-- ------------------------------------------------------------
create table if not exists public.scheduled_messages (
  id uuid primary key default gen_random_uuid(),
  owner_id uuid references auth.users(id) not null,
  to_number text not null,
  text text not null,
  send_at timestamptz not null,
  status text not null default 'pending' check (status in ('pending', 'processing', 'sent', 'failed', 'expired')),
  attempts int not null default 0,
  last_error text,
  sent_at timestamptz,
  created_at timestamptz not null default now(),
  -- New columns for stuck-processing recovery
  claimed_at timestamptz,
  processing_expires_at timestamptz
);

-- Add missing columns idempotently (no-op if already present)
do $$
begin
  if not exists (select 1 from information_schema.columns where table_name = 'scheduled_messages' and column_name = 'claimed_at') then
    alter table public.scheduled_messages add column claimed_at timestamptz;
  end if;
  if not exists (select 1 from information_schema.columns where table_name = 'scheduled_messages' and column_name = 'processing_expires_at') then
    alter table public.scheduled_messages add column processing_expires_at timestamptz;
  end if;
end $$;

-- ------------------------------------------------------------
-- 2. Indexes
-- ------------------------------------------------------------
create index if not exists idx_scheduled_messages_claim on public.scheduled_messages (status, send_at) where status = 'pending';
create index if not exists idx_scheduled_messages_owner on public.scheduled_messages (owner_id);

-- ------------------------------------------------------------
-- 3. RLS Enable (idempotent)
-- ------------------------------------------------------------
do $$
begin
  if not (select relrowsecurity from pg_class where relname = 'scheduled_messages') then
    execute 'alter table public.scheduled_messages enable row level security';
  end if;
end $$;

-- ------------------------------------------------------------
-- 4. RLS Policy: users can manage their own messages
--    Must have BOTH `using` (read) AND `with check` (insert/update)
--    so a user cannot insert rows for another owner.
-- ------------------------------------------------------------
drop policy if exists "Users can manage their own messages" on public.scheduled_messages;
create policy "Users can manage their own messages"
  on public.scheduled_messages
  for all
  using (auth.uid() = owner_id)
  with check (auth.uid() = owner_id);

-- ------------------------------------------------------------
-- 5. claim_messages RPC (SECURITY DEFINER, authenticated only)
--    - Sets search_path = public for hygiene
--    - Owner filter on expiry UPDATE and claim subquery
--    - Returns empty when auth.uid() is null
--    - Revoke from public/anon, grant to authenticated only
-- ------------------------------------------------------------
drop function if exists public.claim_messages(int, int);
create or replace function public.claim_messages(max_rows int, expire_hours int)
returns setof scheduled_messages
language plpgsql security definer set search_path = public as
declare
  expire_limit timestamptz := now() - (expire_hours || ' hours')::interval;
begin
  -- Guard: if called outside a user session, return empty set safely
  if auth.uid() is null then
    return;
  end if;

  -- Mark old messages as expired, scoped to current user only
  update public.scheduled_messages
  set status = 'expired', last_error = 'Message exceeded age limit before sending'
  where status = 'pending'
    and send_at < expire_limit
    and owner_id = auth.uid();

  -- Claim due messages, scoped to current user only, using SKIP LOCKED
  return query
  update public.scheduled_messages
  set status = 'processing',
      claimed_at = now(),
      processing_expires_at = now() + interval '1 hour'  -- e.g. 1 hour timeout
  where id in (
    select id
    from public.scheduled_messages
    where status = 'pending'
      and send_at <= now()
      and owner_id = auth.uid()          -- <--- owner filter
    order by send_at asc
    limit max_rows
    for update skip locked
  )
  returning *;
end;
$$

-- Grant execute ONLY to authenticated users; lock down public/anon
revoke execute on function public.claim_messages from public, anon;
grant execute on function public.claim_messages to authenticated;

-- ------------------------------------------------------------
-- 6. recover_stuck_messages RPC (SECURITY DEFINER, authenticated only)
--    Moves rows stuck in 'processing' back to 'pending' if they
--    exceeded the timeout, increments attempts, sets last_error.
--    If attempts >= 3, marks as 'failed'.
-- ------------------------------------------------------------
drop function if exists public.recover_stuck_messages(int);
create or replace function public.recover_stuck_messages(stuck_minutes int)
returns setof scheduled_messages
language plpgsql security definer set search_path = public as
begin
  if auth.uid() is null then
    return;
  end if;

  update public.scheduled_messages
  set status = case
    when attempts + 1 >= 3 then 'failed'
    else 'pending'
  end,
      attempts = attempts + 1,
      last_error = case
        when attempts + 1 >= 3 then 'failed after max retries'
        when claimed_at < now() - interval '${stuck_minutes} minutes' then 'recovered from stuck processing'
        else last_error
      end,
      claimed_at = case
        when status = 'pending' then now()
        else claimed_at
      end,
      processing_expires_at = null
  where status = 'processing'
    and (claimed_at is null or claimed_at < now() - interval '${stuck_minutes} minutes');

  return query
  select *
  from public.scheduled_messages
  where id in (
    select id
    from public.scheduled_messages
    where status != 'pending'
      and (claimed_at is null or claimed_at < now() - interval '${stuck_minutes} minutes')
  );
end;
$$

revoke execute on function public.recover_stuck_messages from public, anon;
grant execute on function public.recover_stuck_messages to authenticated;

-- ------------------------------------------------------------
-- 7. Verification / Test note (comment block, not executable)
-- ------------------------------------------------------------
-- Test: As user A, insert a row. As user B, call claim_messages ->
-- must return 0 rows and must NOT expire user A's row (owner_id filter).
-- Test: As user A, call recover_stuck_messages -> must only affect A's rows.
