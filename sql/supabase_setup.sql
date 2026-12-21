-- 1. Create the table
create table public.scheduled_messages (
  id uuid primary key default gen_random_uuid(),
  owner_id uuid references auth.users(id) not null default auth.uid(),
  to_number text not null,
  text text not null,
  send_at timestamptz not null,
  status text not null default 'pending' check (status in ('pending', 'processing', 'sent', 'failed', 'expired')),
  attempts int not null default 0,
  last_error text,
  sent_at timestamptz,
  created_at timestamptz not null default now()
);

-- 2. Indexing for performance
create index idx_scheduled_messages_claim on public.scheduled_messages (status, send_at) where status = 'pending';
create index idx_scheduled_messages_owner on public.scheduled_messages (owner_id);

-- 3. Enable RLS
alter table public.scheduled_messages enable row level security;

-- 4. Policies
create policy "Users can manage their own messages"
  on public.scheduled_messages
  for all
  using (auth.uid() = owner_id);

-- 5. RPC for atomic claiming
-- This ensures multiple devices (if ever used) or concurrent worker loops 
-- don't send the same message twice.
create or replace function claim_messages(max_rows int, expire_hours int)
returns setof scheduled_messages as $$
declare
  expire_limit timestamptz := now() - (expire_hours || ' hours')::interval;
begin
  -- First, mark old messages as expired
  update scheduled_messages
  set status = 'expired', last_error = 'Message exceeded age limit before sending'
  where status = 'pending' and send_at < expire_limit;

  -- Then claim due messages
  return query
  update scheduled_messages
  set status = 'processing'
  where id in (
    select id
    from scheduled_messages
    where status = 'pending'
      and send_at <= now()
    order by send_at asc
    limit max_rows
    for update skip locked
  )
  returning *;
end;
$$ language plpgsql security definer;
