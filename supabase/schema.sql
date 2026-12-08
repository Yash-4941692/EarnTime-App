-- REQUIRED INSTALL: run this entire file, in order, in Supabase Dashboard > SQL Editor.
-- It creates the shared wallet ledger, per-device activity/state sync, reserve-ranked groups, and study invites with private Android push-token registration.
-- Safe to re-run after partial or previous installs.
create extension if not exists pgcrypto;

create table if not exists public.profiles (
  id uuid primary key references auth.users(id) on delete cascade,
  display_name text not null default 'EarnTime member',
  total_on_ms bigint not null default 0 check (total_on_ms >= 0),
  productive_focus_ms bigint not null default 0 check (productive_focus_ms >= 0),
  wallet_remaining_ms bigint not null default 0 check (wallet_remaining_ms >= 0),
  updated_at timestamptz not null default now()
);

-- Keep the focus total for account analytics and the current phone reserve for rankings.
alter table public.profiles add column if not exists productive_focus_ms bigint not null default 0;
alter table public.profiles drop constraint if exists profiles_productive_focus_ms_check;
alter table public.profiles add constraint profiles_productive_focus_ms_check check (productive_focus_ms >= 0);
alter table public.profiles add column if not exists wallet_remaining_ms bigint not null default 0;
alter table public.profiles drop constraint if exists profiles_wallet_remaining_ms_check;
alter table public.profiles add constraint profiles_wallet_remaining_ms_check check (wallet_remaining_ms >= 0);
comment on column public.profiles.wallet_remaining_ms is
  'Reserved spendable time for the phone that last synced; this is not the sum of all device reserves.';

-- Legacy account snapshot retained for upgrade migration and older app builds.
-- New clients use per-device state rows and the transactional shared-wallet ledger below.
create table if not exists public.earntime_state (
  user_id uuid primary key references auth.users(id) on delete cascade,
  state jsonb not null default '{}'::jsonb check (jsonb_typeof(state) = 'object'),
  state_updated_at_ms bigint not null default 0 check (state_updated_at_ms between 0 and 32503680000000),
  updated_at timestamptz not null default now()
);

-- Device-scoped state keeps simultaneous installs from replacing another device's
-- rules/progress. The wallet and combined activity are stored in separate tables.
create table if not exists public.earntime_device_states (
  user_id uuid not null references auth.users(id) on delete cascade,
  device_id uuid not null,
  state jsonb not null default '{}'::jsonb check (jsonb_typeof(state) = 'object'),
  state_updated_at_ms bigint not null default 0 check (state_updated_at_ms between 0 and 32503680000000),
  updated_at timestamptz not null default now(),
  primary key (user_id, device_id)
);

-- The shared wallet is split into unreserved account time and per-device offline
-- reserves. The sum is the account balance; only this RPC can move or spend it.
create table if not exists public.earntime_wallets (
  user_id uuid primary key references auth.users(id) on delete cascade,
  shared_available_ms bigint not null default 0 check (shared_available_ms between 0 and 86400000),
  legacy_productive_focus_ms bigint not null default 0 check (legacy_productive_focus_ms >= 0),
  legacy_tracking_ms bigint not null default 0 check (legacy_tracking_ms >= 0),
  legacy_milestone_hours integer not null default 0 check (legacy_milestone_hours in (0, 50, 100, 200, 500, 1000)),
  revision bigint not null default 0 check (revision >= 0),
  updated_at timestamptz not null default now()
);

alter table public.earntime_wallets add column if not exists legacy_milestone_hours integer not null default 0;
alter table public.earntime_wallets drop constraint if exists earntime_wallets_legacy_milestone_hours_check;
alter table public.earntime_wallets add constraint earntime_wallets_legacy_milestone_hours_check
  check (legacy_milestone_hours in (0, 50, 100, 200, 500, 1000));
alter table public.earntime_wallets add column if not exists revision bigint not null default 0;
alter table public.earntime_wallets drop constraint if exists earntime_wallets_revision_check;
alter table public.earntime_wallets add constraint earntime_wallets_revision_check check (revision >= 0);

create table if not exists public.earntime_wallet_devices (
  user_id uuid not null references public.earntime_wallets(user_id) on delete cascade,
  device_id uuid not null,
  reserved_ms bigint not null default 0 check (reserved_ms between 0 and 86400000),
  allowance_target_ms bigint not null default 300000 check (allowance_target_ms between 0 and 7200000),
  updated_at timestamptz not null default now(),
  primary key (user_id, device_id)
);

-- Each event is a stable, per-install activity identifier. Monotonic cumulative
-- counters make retries safe after timeouts and across simultaneous sync calls.
create table if not exists public.earntime_activity_events (
  user_id uuid not null,
  device_id uuid not null,
  event_id uuid not null,
  activity_date date not null,
  tracking_ms bigint not null default 0 check (tracking_ms between 0 and 90000000),
  focus_ms bigint not null default 0 check (focus_ms between 0 and 90000000),
  spend_ms bigint not null default 0 check (spend_ms between 0 and 86400000),
  ratio_study_minutes integer not null check (ratio_study_minutes between 15 and 180),
  ratio_break_minutes integer not null check (ratio_break_minutes between 1 and 30),
  updated_at timestamptz not null default now(),
  primary key (user_id, device_id, event_id),
  foreign key (user_id, device_id)
    references public.earntime_wallet_devices(user_id, device_id) on delete cascade
);
-- A checkpoint can add a capped 24-hour catch-up to an event that was just under one hour old.
alter table public.earntime_activity_events drop constraint if exists earntime_activity_events_tracking_ms_check;
alter table public.earntime_activity_events add constraint earntime_activity_events_tracking_ms_check
  check (tracking_ms between 0 and 90000000);
alter table public.earntime_activity_events drop constraint if exists earntime_activity_events_focus_ms_check;
alter table public.earntime_activity_events add constraint earntime_activity_events_focus_ms_check
  check (focus_ms between 0 and 90000000);
create index if not exists earntime_activity_events_user_date_idx
  on public.earntime_activity_events(user_id, activity_date);

create table if not exists public.earntime_device_earn_remainders (
  user_id uuid not null,
  device_id uuid not null,
  ratio_study_minutes integer not null check (ratio_study_minutes between 15 and 180),
  ratio_break_minutes integer not null check (ratio_break_minutes between 1 and 30),
  remainder bigint not null default 0 check (remainder between 0 and 179),
  primary key (user_id, device_id, ratio_study_minutes, ratio_break_minutes),
  foreign key (user_id, device_id)
    references public.earntime_wallet_devices(user_id, device_id) on delete cascade
);

create table if not exists public.earntime_wallet_ledger (
  id bigint generated always as identity primary key,
  user_id uuid not null references auth.users(id) on delete cascade,
  device_id uuid,
  entry_type text not null check (entry_type in ('earn', 'spend', 'reserve', 'release', 'milestone')),
  amount_ms bigint not null check (amount_ms > 0),
  activity_event_id uuid,
  cumulative_ms bigint,
  details jsonb not null default '{}'::jsonb check (jsonb_typeof(details) = 'object'),
  created_at timestamptz not null default now(),
  unique (user_id, device_id, activity_event_id, entry_type, cumulative_ms)
);

create table if not exists public.earntime_wallet_milestones (
  user_id uuid not null references auth.users(id) on delete cascade,
  milestone_hours integer not null check (milestone_hours in (50, 100, 200, 500, 1000)),
  bonus_ms bigint not null check (bonus_ms >= 0),
  bonus_xp bigint not null check (bonus_xp >= 0),
  awarded_at timestamptz not null default now(),
  primary key (user_id, milestone_hours)
);

create table if not exists public.groups (
  id uuid primary key default gen_random_uuid(),
  name text not null check (char_length(name) between 2 and 48),
  visibility text not null check (visibility in ('public', 'private')),
  invite_code text not null unique default upper(encode(gen_random_bytes(5), 'hex')),
  created_by uuid not null references public.profiles(id) on delete cascade,
  created_at timestamptz not null default now()
);

create table if not exists public.group_members (
  group_id uuid not null references public.groups(id) on delete cascade,
  user_id uuid not null references public.profiles(id) on delete cascade,
  joined_at timestamptz not null default now(),
  primary key (group_id, user_id)
);

create index if not exists group_members_user_id_idx on public.group_members(user_id);
create index if not exists group_members_group_id_idx on public.group_members(group_id);

-- Only Productive and Half-unproductive app names are shared, per group; no per-app time is stored.
create table if not exists public.group_app_rules (
  group_id uuid not null,
  user_id uuid not null,
  package_name text not null check (package_name ~ '^[A-Za-z0-9_]+([.][A-Za-z0-9_]+)+$'),
  app_name text not null check (char_length(app_name) between 1 and 160),
  category text not null check (category in ('productive', 'half')),
  updated_at timestamptz not null default now(),
  primary key (group_id, user_id, package_name),
  foreign key (group_id, user_id) references public.group_members(group_id, user_id) on delete cascade
);

-- In-app study invitations are visible only through recipient-scoped RPCs.
create table if not exists public.earntime_study_invites (
  id uuid primary key default gen_random_uuid(),
  group_id uuid not null,
  sender_id uuid not null,
  recipient_id uuid not null,
  message text not null default 'Let''s study together!' check (char_length(message) between 1 and 160),
  status text not null default 'pending' check (status in ('pending', 'accepted', 'dismissed')),
  created_at timestamptz not null default now(),
  responded_at timestamptz,
  check (sender_id <> recipient_id),
  foreign key (group_id, sender_id) references public.group_members(group_id, user_id) on delete cascade,
  foreign key (group_id, recipient_id) references public.group_members(group_id, user_id) on delete cascade
);
create unique index if not exists earntime_study_invites_pending_unique_idx
  on public.earntime_study_invites(group_id, sender_id, recipient_id) where status = 'pending';
create index if not exists earntime_study_invites_recipient_idx
  on public.earntime_study_invites(recipient_id, created_at desc) where status = 'pending';

-- FCM tokens are private device credentials. Clients can only register/unregister their own rows via RPC.
create table if not exists public.earntime_study_push_devices (
  user_id uuid not null references auth.users(id) on delete cascade,
  device_id uuid not null,
  fcm_token text not null check (char_length(fcm_token) between 20 and 4096),
  updated_at timestamptz not null default now(),
  primary key (user_id, device_id),
  unique (fcm_token)
);
create index if not exists earntime_study_push_devices_user_idx
  on public.earntime_study_push_devices(user_id);

alter table public.profiles enable row level security;
alter table public.earntime_state enable row level security;
alter table public.earntime_device_states enable row level security;
alter table public.earntime_wallets enable row level security;
alter table public.earntime_wallet_devices enable row level security;
alter table public.earntime_activity_events enable row level security;
alter table public.earntime_device_earn_remainders enable row level security;
alter table public.earntime_wallet_ledger enable row level security;
alter table public.earntime_wallet_milestones enable row level security;
alter table public.groups enable row level security;
alter table public.group_members enable row level security;
alter table public.group_app_rules enable row level security;
alter table public.earntime_study_invites enable row level security;
alter table public.earntime_study_push_devices enable row level security;

create or replace function public.can_view_earntime_profile(p_profile_id uuid)
returns boolean
language sql
stable
security definer
set search_path = public
as $$
  select p_profile_id = auth.uid() or exists (
    select 1 from public.group_members mine
    join public.group_members theirs on theirs.group_id = mine.group_id
    where mine.user_id = auth.uid() and theirs.user_id = p_profile_id
  );
$$;
revoke all on function public.can_view_earntime_profile(uuid) from public;
grant execute on function public.can_view_earntime_profile(uuid) to authenticated;

drop policy if exists "Authenticated users can read group leaderboard profiles" on public.profiles;
drop policy if exists "Group members can view leaderboard profiles" on public.profiles;
create policy "Group members can view leaderboard profiles"
  on public.profiles for select to authenticated using (public.can_view_earntime_profile(id));
drop policy if exists "Users create their own profile" on public.profiles;
create policy "Users create their own profile"
  on public.profiles for insert to authenticated with check (id = auth.uid());
drop policy if exists "Users update their own profile" on public.profiles;
create policy "Users update their own profile"
  on public.profiles for update to authenticated using (id = auth.uid()) with check (id = auth.uid());

-- Legacy total-on profile RPC retained for older app builds and their backup migration.
create or replace function public.sync_earntime_profile(p_display_name text, p_total_on_ms bigint)
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare result jsonb;
begin
  if auth.uid() is null then raise exception 'Sign in required'; end if;
  insert into public.profiles as current_profile(id, display_name, total_on_ms)
    values (auth.uid(), coalesce(nullif(trim(p_display_name), ''), 'EarnTime member'), greatest(coalesce(p_total_on_ms, 0), 0))
  on conflict (id) do update set
    display_name = excluded.display_name,
    total_on_ms = greatest(current_profile.total_on_ms, excluded.total_on_ms),
    updated_at = now();
  select jsonb_build_object('id', id, 'total_on_ms', total_on_ms)
    into result from public.profiles where id = auth.uid();
  return result;
end;
$$;
revoke all on function public.sync_earntime_profile(text, bigint) from public;
grant execute on function public.sync_earntime_profile(text, bigint) to authenticated;

-- The competitive score is focused time, not general EarnTime-on time.
create or replace function public.sync_earntime_productive_profile(p_display_name text, p_productive_focus_ms bigint)
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare
  result jsonb;
  wallet_exists boolean;
  derived_score bigint;
begin
  if auth.uid() is null then raise exception 'Sign in required'; end if;
  select exists (select 1 from public.earntime_wallets where user_id = auth.uid()) into wallet_exists;
  if wallet_exists then
    select wallet.legacy_productive_focus_ms + coalesce(sum(activity.focus_ms), 0)
      into derived_score
      from public.earntime_wallets wallet
      left join public.earntime_activity_events activity on activity.user_id = wallet.user_id
      where wallet.user_id = auth.uid()
      group by wallet.legacy_productive_focus_ms;
  else
    derived_score := greatest(coalesce(p_productive_focus_ms, 0), 0);
  end if;
  insert into public.profiles as current_profile(id, display_name, productive_focus_ms)
    values (auth.uid(), coalesce(nullif(trim(p_display_name), ''), 'EarnTime member'), greatest(coalesce(derived_score, 0), 0))
  on conflict (id) do update set
    display_name = excluded.display_name,
    productive_focus_ms = case when wallet_exists then greatest(coalesce(derived_score, 0), 0)
      else greatest(current_profile.productive_focus_ms, excluded.productive_focus_ms) end,
    updated_at = now();
  select jsonb_build_object('id', id, 'productive_focus_ms', productive_focus_ms)
    into result from public.profiles where id = auth.uid();
  return result;
end;
$$;
revoke all on function public.sync_earntime_productive_profile(text, bigint) from public;
grant execute on function public.sync_earntime_productive_profile(text, bigint) to authenticated;

drop policy if exists "Users read their own account state" on public.earntime_state;
create policy "Users read their own account state"
  on public.earntime_state for select to authenticated using (user_id = auth.uid());
-- Writes go through a SECURITY DEFINER RPC that checks auth.uid(); direct client writes are not granted.
revoke insert, update, delete on public.earntime_state from anon, authenticated;
grant select on public.earntime_state to authenticated;

create or replace function public.sync_earntime_state(p_state jsonb, p_state_updated_at_ms bigint)
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare
  candidate jsonb;
  current_state jsonb;
  current_updated_at bigint;
  legacy_total bigint := 0;
  candidate_time bigint;
begin
  if auth.uid() is null then raise exception 'Sign in required'; end if;
  if p_state is null or jsonb_typeof(p_state) <> 'object' then raise exception 'Invalid EarnTime state'; end if;
  if p_state_updated_at_ms is null or p_state_updated_at_ms < 0
      or p_state_updated_at_ms > 32503680000000 then raise exception 'Invalid EarnTime state timestamp'; end if;
  if octet_length(p_state::text) > 262144 then raise exception 'EarnTime state is too large'; end if;

  candidate := p_state || jsonb_build_object('state_updated_at_ms', p_state_updated_at_ms);
  insert into public.earntime_state(user_id, state, state_updated_at_ms)
    values (auth.uid(), candidate, p_state_updated_at_ms)
    on conflict (user_id) do nothing;

  if found then
    -- Older app versions stored only leaderboard time in profiles; carry that forward on first backup.
    select coalesce(total_on_ms, 0) into legacy_total from public.profiles where id = auth.uid();
    legacy_total := greatest(coalesce(legacy_total, 0), 0);
    if legacy_total > greatest(coalesce((candidate->>'tracking_hours_ms')::bigint, 0), 0) then
      candidate := jsonb_set(candidate, '{tracking_hours_ms}', to_jsonb(legacy_total), true);
      candidate_time := greatest(p_state_updated_at_ms + 1, (extract(epoch from clock_timestamp()) * 1000)::bigint);
      candidate := jsonb_set(candidate, '{state_updated_at_ms}', to_jsonb(candidate_time), true);
      update public.earntime_state set state = candidate,
        state_updated_at_ms = candidate_time, updated_at = now() where user_id = auth.uid();
    end if;
    return candidate;
  end if;

  select state, state_updated_at_ms into current_state, current_updated_at
    from public.earntime_state where user_id = auth.uid() for update;
  if p_state_updated_at_ms > current_updated_at then
    update public.earntime_state set state = candidate,
      state_updated_at_ms = p_state_updated_at_ms, updated_at = now() where user_id = auth.uid();
    return candidate;
  end if;
  return current_state;
end;
$$;
revoke all on function public.sync_earntime_state(jsonb, bigint) from public;
grant execute on function public.sync_earntime_state(jsonb, bigint) to authenticated;

-- Per-device settings/progress snapshots never replace another device's state.
drop policy if exists "Users read their own device states" on public.earntime_device_states;
create policy "Users read their own device states"
  on public.earntime_device_states for select to authenticated using (user_id = auth.uid());
revoke insert, update, delete on public.earntime_device_states from anon, authenticated;
grant select on public.earntime_device_states to authenticated;

create or replace function public.sync_earntime_device_state(
  p_device_id uuid, p_state jsonb, p_state_updated_at_ms bigint
)
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare
  candidate jsonb;
  current_state jsonb;
  current_updated_at bigint;
begin
  if auth.uid() is null then raise exception 'Sign in required'; end if;
  if p_device_id is null then raise exception 'Device ID is required'; end if;
  if p_state is null or jsonb_typeof(p_state) <> 'object' then raise exception 'Invalid device state'; end if;
  if p_state_updated_at_ms is null or p_state_updated_at_ms < 0
      or p_state_updated_at_ms > 32503680000000 then raise exception 'Invalid device state timestamp'; end if;
  if octet_length(p_state::text) > 262144 then raise exception 'Device state is too large'; end if;

  -- Never accept a client snapshot as a balance or leaderboard score source.
  candidate := (p_state - 'balance_ms' - 'device_reserved_ms' - 'shared_balance_ms'
      - 'productive_focus_ms') || jsonb_build_object('state_updated_at_ms', p_state_updated_at_ms);
  insert into public.earntime_device_states(user_id, device_id, state, state_updated_at_ms)
    values (auth.uid(), p_device_id, candidate, p_state_updated_at_ms)
    on conflict (user_id, device_id) do nothing;
  select state, state_updated_at_ms into current_state, current_updated_at
    from public.earntime_device_states
    where user_id = auth.uid() and device_id = p_device_id for update;
  if p_state_updated_at_ms > current_updated_at then
    update public.earntime_device_states set state = candidate,
      state_updated_at_ms = p_state_updated_at_ms, updated_at = now()
      where user_id = auth.uid() and device_id = p_device_id;
    current_state := candidate;
    current_updated_at := p_state_updated_at_ms;
  end if;
  return jsonb_build_object('state', current_state, 'state_updated_at_ms', current_updated_at);
end;
$$;
revoke all on function public.sync_earntime_device_state(uuid, jsonb, bigint) from public;
grant execute on function public.sync_earntime_device_state(uuid, jsonb, bigint) to authenticated;

revoke all on public.earntime_wallets, public.earntime_wallet_devices,
  public.earntime_activity_events, public.earntime_device_earn_remainders,
  public.earntime_wallet_ledger, public.earntime_wallet_milestones,
  public.earntime_study_invites, public.earntime_study_push_devices from anon, authenticated;

create or replace function public.sync_earntime_shared_wallet(
  p_device_id uuid,
  p_initial_balance_ms bigint,
  p_initial_productive_focus_ms bigint,
  p_initial_tracking_ms bigint,
  p_initial_milestone_hours integer,
  p_allowance_target_ms bigint,
  p_events jsonb
)
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare
  max_wallet_ms constant bigint := 86400000;
  max_activity_event_ms constant bigint := 90000000;
  seed_balance bigint;
  legacy_focus bigint := 0;
  legacy_tracking bigint := 0;
  legacy_milestone integer := 0;
  profile_focus bigint := 0;
  wallet public.earntime_wallets%rowtype;
  device_wallet public.earntime_wallet_devices%rowtype;
  activity public.earntime_activity_events%rowtype;
  item jsonb;
  v_event_id uuid;
  v_activity_date date;
  input_tracking bigint;
  input_focus bigint;
  input_spend bigint;
  study_minutes integer;
  break_minutes integer;
  new_tracking bigint;
  new_focus bigint;
  new_spend bigint;
  delta_focus bigint;
  delta_spend bigint;
  remainder_ms bigint;
  numerator bigint;
  reward_ms bigint;
  credit_ms bigint;
  total_reserved bigint;
  total_wallet bigint;
  total_focus bigint;
  total_tracking bigint;
  today_focus bigint;
  v_milestone_hours integer;
  v_milestone_bonus_ms bigint;
  v_milestone_bonus_xp bigint;
  affected integer;
  accepted_events jsonb := '[]'::jsonb;
  last_milestone integer := 0;
  new_target bigint;
  wallet_revision bigint;
begin
  if auth.uid() is null then raise exception 'Sign in required'; end if;
  if p_device_id is null then raise exception 'Device ID is required'; end if;
  if p_initial_balance_ms is null or p_initial_balance_ms < 0 then raise exception 'Invalid initial wallet balance'; end if;
  if p_initial_productive_focus_ms is null or p_initial_productive_focus_ms < 0
      or p_initial_tracking_ms is null or p_initial_tracking_ms < 0 then
    raise exception 'Invalid initial activity totals';
  end if;
  if coalesce(p_initial_milestone_hours, 0) not in (0, 50, 100, 200, 500, 1000) then
    raise exception 'Invalid initial milestone';
  end if;
  if p_allowance_target_ms is null or p_allowance_target_ms < 0 or p_allowance_target_ms > 7200000 then
    raise exception 'Offline allowance must be between zero and 120 minutes';
  end if;
  if p_events is null or jsonb_typeof(p_events) <> 'array' then raise exception 'Invalid activity event list'; end if;
  if jsonb_array_length(p_events) > 500 or octet_length(p_events::text) > 262144 then
    raise exception 'Activity event batch is too large';
  end if;

  -- Migrate the one legacy account snapshot once. If no cloud snapshot exists,
  -- only the first device's initial balance is used; later devices cannot mint it again.
  select case
      when coalesce(state->>'balance_ms', '') ~ '^[0-9]{1,12}$'
        then least((state->>'balance_ms')::bigint, max_wallet_ms)
      else least(greatest(p_initial_balance_ms, 0), max_wallet_ms)
    end,
    case when coalesce(state->>'productive_focus_ms', '') ~ '^[0-9]{1,18}$'
      then greatest((state->>'productive_focus_ms')::bigint, 0)
      else greatest(p_initial_productive_focus_ms, 0) end,
    case when coalesce(state->>'tracking_hours_ms', '') ~ '^[0-9]{1,18}$'
      then greatest((state->>'tracking_hours_ms')::bigint, 0)
      else greatest(p_initial_tracking_ms, 0) end,
    case when coalesce(state->>'last_milestone_hours', '') in ('50', '100', '200', '500', '1000')
      then (state->>'last_milestone_hours')::integer
      else coalesce(p_initial_milestone_hours, 0) end
    into seed_balance, legacy_focus, legacy_tracking, legacy_milestone
    from public.earntime_state where user_id = auth.uid() for update;
  if not found then
    seed_balance := least(greatest(p_initial_balance_ms, 0), max_wallet_ms);
    legacy_focus := greatest(p_initial_productive_focus_ms, 0);
    legacy_tracking := greatest(p_initial_tracking_ms, 0);
    legacy_milestone := coalesce(p_initial_milestone_hours, 0);
  end if;
  select coalesce(productive_focus_ms, 0) into profile_focus
    from public.profiles where id = auth.uid();
  legacy_focus := greatest(coalesce(legacy_focus, 0), coalesce(profile_focus, 0), p_initial_productive_focus_ms);
  legacy_tracking := greatest(coalesce(legacy_tracking, 0), p_initial_tracking_ms);
  legacy_milestone := greatest(coalesce(legacy_milestone, 0), coalesce(p_initial_milestone_hours, 0));

  insert into public.earntime_wallets(user_id, shared_available_ms,
      legacy_productive_focus_ms, legacy_tracking_ms, legacy_milestone_hours)
    values (auth.uid(), seed_balance, legacy_focus, legacy_tracking, legacy_milestone)
    on conflict (user_id) do nothing;
  select * into wallet from public.earntime_wallets where user_id = auth.uid() for update;

  insert into public.earntime_wallet_devices(user_id, device_id, reserved_ms, allowance_target_ms)
    values (auth.uid(), p_device_id, 0, least(p_allowance_target_ms, 7200000))
    on conflict (user_id, device_id) do nothing;
  select * into device_wallet from public.earntime_wallet_devices
    where user_id = auth.uid() and device_id = p_device_id for update;

  for item in select value from jsonb_array_elements(p_events) as input(value) loop
    if jsonb_typeof(item) <> 'object'
        or coalesce(item->>'event_id', '') !~ '^[0-9a-fA-F-]{36}$'
        or coalesce(item->>'activity_date', '') !~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$' then
      raise exception 'Invalid activity event';
    end if;
    v_event_id := (item->>'event_id')::uuid;
    v_activity_date := (item->>'activity_date')::date;
    if coalesce(item->>'tracking_ms', '') !~ '^[0-9]{1,12}$'
        or coalesce(item->>'focus_ms', '') !~ '^[0-9]{1,12}$'
        or coalesce(item->>'spend_ms', '') !~ '^[0-9]{1,12}$'
        or coalesce(item->>'ratio_study_minutes', '') !~ '^[0-9]{1,3}$'
        or coalesce(item->>'ratio_break_minutes', '') !~ '^[0-9]{1,2}$' then
      raise exception 'Invalid activity event counters';
    end if;
    input_tracking := (item->>'tracking_ms')::bigint;
    input_focus := (item->>'focus_ms')::bigint;
    input_spend := (item->>'spend_ms')::bigint;
    study_minutes := (item->>'ratio_study_minutes')::integer;
    break_minutes := (item->>'ratio_break_minutes')::integer;
    if input_tracking > max_activity_event_ms or input_focus > input_tracking or input_spend > max_wallet_ms
        or study_minutes not between 15 and 180 or break_minutes not between 1 and 30 then
      raise exception 'Activity event is outside the allowed range';
    end if;

    insert into public.earntime_activity_events(user_id, device_id, event_id, activity_date,
        tracking_ms, focus_ms, spend_ms, ratio_study_minutes, ratio_break_minutes)
      values (auth.uid(), p_device_id, v_event_id, v_activity_date, 0, 0, 0, study_minutes, break_minutes)
      on conflict (user_id, device_id, event_id) do nothing;
    select * into activity from public.earntime_activity_events
      where user_id = auth.uid() and device_id = p_device_id and event_id = v_event_id for update;
    if activity.activity_date <> v_activity_date
        or activity.ratio_study_minutes <> study_minutes
        or activity.ratio_break_minutes <> break_minutes then
      raise exception 'An activity event cannot be changed after it is created';
    end if;

    new_tracking := greatest(activity.tracking_ms, input_tracking);
    new_focus := greatest(activity.focus_ms, input_focus);
    new_spend := greatest(activity.spend_ms, input_spend);
    delta_focus := new_focus - activity.focus_ms;
    delta_spend := new_spend - activity.spend_ms;
    if delta_spend > device_wallet.reserved_ms then
      raise exception 'This device exceeded its reserved offline allowance. Reconnect and sync before continuing.';
    end if;
    update public.earntime_activity_events set tracking_ms = new_tracking,
        focus_ms = new_focus, spend_ms = new_spend, updated_at = now()
      where user_id = auth.uid() and device_id = p_device_id and event_id = v_event_id;

    if delta_focus > 0 then
      insert into public.earntime_device_earn_remainders(user_id, device_id,
          ratio_study_minutes, ratio_break_minutes, remainder)
        values (auth.uid(), p_device_id, study_minutes, break_minutes, 0)
        on conflict (user_id, device_id, ratio_study_minutes, ratio_break_minutes) do nothing;
      select remainder into remainder_ms from public.earntime_device_earn_remainders
        where user_id = auth.uid() and device_id = p_device_id
          and ratio_study_minutes = study_minutes and ratio_break_minutes = break_minutes for update;
      numerator := delta_focus * break_minutes + remainder_ms;
      reward_ms := numerator / study_minutes;
      update public.earntime_device_earn_remainders set remainder = numerator % study_minutes
        where user_id = auth.uid() and device_id = p_device_id
          and ratio_study_minutes = study_minutes and ratio_break_minutes = break_minutes;
      if reward_ms > 0 then
        select coalesce(sum(reserved_ms), 0) into total_reserved
          from public.earntime_wallet_devices where user_id = auth.uid();
        total_wallet := wallet.shared_available_ms + total_reserved;
        credit_ms := least(reward_ms, greatest(0, max_wallet_ms - total_wallet));
        if credit_ms > 0 then
          update public.earntime_wallets set shared_available_ms = shared_available_ms + credit_ms,
              updated_at = now() where user_id = auth.uid();
          wallet.shared_available_ms := wallet.shared_available_ms + credit_ms;
          insert into public.earntime_wallet_ledger(user_id, device_id, entry_type, amount_ms,
              activity_event_id, cumulative_ms, details)
            values (auth.uid(), p_device_id, 'earn', credit_ms, v_event_id, new_focus,
              jsonb_build_object('focus_delta_ms', delta_focus, 'ratio_study_minutes', study_minutes,
                'ratio_break_minutes', break_minutes));
        end if;
      end if;
    end if;

    if delta_spend > 0 then
      update public.earntime_wallet_devices set reserved_ms = reserved_ms - delta_spend,
          updated_at = now()
        where user_id = auth.uid() and device_id = p_device_id;
      device_wallet.reserved_ms := device_wallet.reserved_ms - delta_spend;
      insert into public.earntime_wallet_ledger(user_id, device_id, entry_type, amount_ms,
          activity_event_id, cumulative_ms, details)
        values (auth.uid(), p_device_id, 'spend', delta_spend, v_event_id, new_spend,
          jsonb_build_object('activity_date', v_activity_date));
    end if;

    accepted_events := accepted_events || jsonb_build_array(jsonb_build_object(
      'event_id', v_event_id, 'tracking_ms', new_tracking, 'focus_ms', new_focus, 'spend_ms', new_spend));
  end loop;

  select wallet.legacy_productive_focus_ms + coalesce(sum(activity_event.focus_ms), 0),
      wallet.legacy_tracking_ms + coalesce(sum(activity_event.tracking_ms), 0),
      coalesce(sum(activity_event.focus_ms) filter
        (where activity_event.activity_date = (now() at time zone 'utc')::date), 0)
    into total_focus, total_tracking, today_focus
    from public.earntime_activity_events as activity_event
    where activity_event.user_id = auth.uid();

  for v_milestone_hours, v_milestone_bonus_ms, v_milestone_bonus_xp in
    select milestones.hours, milestones.break_ms, milestones.xp
    from (values (50, 900000::bigint, 50::bigint), (100, 1800000::bigint, 100::bigint),
                 (200, 3600000::bigint, 200::bigint), (500, 7200000::bigint, 500::bigint),
                 (1000, 14400000::bigint, 1000::bigint)) as milestones(hours, break_ms, xp)
    where total_tracking >= milestones.hours::bigint * 3600000
      and milestones.hours > wallet.legacy_milestone_hours
    order by milestones.hours
  loop
    insert into public.earntime_wallet_milestones(user_id, milestone_hours, bonus_ms, bonus_xp)
      values (auth.uid(), v_milestone_hours, v_milestone_bonus_ms, v_milestone_bonus_xp)
      on conflict (user_id, milestone_hours) do nothing;
    get diagnostics affected = row_count;
    if affected > 0 then
      select coalesce(sum(reserved_ms), 0) into total_reserved
        from public.earntime_wallet_devices where user_id = auth.uid();
      total_wallet := wallet.shared_available_ms + total_reserved;
      credit_ms := least(v_milestone_bonus_ms, greatest(0, max_wallet_ms - total_wallet));
      if credit_ms > 0 then
        update public.earntime_wallets set shared_available_ms = shared_available_ms + credit_ms,
            updated_at = now() where user_id = auth.uid();
        wallet.shared_available_ms := wallet.shared_available_ms + credit_ms;
        insert into public.earntime_wallet_ledger(user_id, device_id, entry_type, amount_ms, details)
          values (auth.uid(), p_device_id, 'milestone', credit_ms,
            jsonb_build_object('milestone_hours', v_milestone_hours, 'bonus_xp', v_milestone_bonus_xp));
      end if;
    end if;
  end loop;
  select greatest(wallet.legacy_milestone_hours, coalesce(max(awarded.milestone_hours), 0)) into last_milestone
    from public.earntime_wallet_milestones as awarded where awarded.user_id = auth.uid();

  new_target := least(p_allowance_target_ms, 7200000);
  if device_wallet.reserved_ms > new_target then
    credit_ms := device_wallet.reserved_ms - new_target;
    update public.earntime_wallet_devices set reserved_ms = new_target,
        allowance_target_ms = new_target, updated_at = now()
      where user_id = auth.uid() and device_id = p_device_id;
    update public.earntime_wallets set shared_available_ms = shared_available_ms + credit_ms,
        updated_at = now() where user_id = auth.uid();
    wallet.shared_available_ms := wallet.shared_available_ms + credit_ms;
    device_wallet.reserved_ms := new_target;
    insert into public.earntime_wallet_ledger(user_id, device_id, entry_type, amount_ms, details)
      values (auth.uid(), p_device_id, 'release', credit_ms, jsonb_build_object('target_ms', new_target));
  elsif device_wallet.reserved_ms < new_target then
    credit_ms := least(new_target - device_wallet.reserved_ms, wallet.shared_available_ms);
    update public.earntime_wallet_devices set reserved_ms = reserved_ms + credit_ms,
        allowance_target_ms = new_target, updated_at = now()
      where user_id = auth.uid() and device_id = p_device_id;
    update public.earntime_wallets set shared_available_ms = shared_available_ms - credit_ms,
        updated_at = now() where user_id = auth.uid();
    wallet.shared_available_ms := wallet.shared_available_ms - credit_ms;
    device_wallet.reserved_ms := device_wallet.reserved_ms + credit_ms;
    if credit_ms > 0 then
      insert into public.earntime_wallet_ledger(user_id, device_id, entry_type, amount_ms, details)
        values (auth.uid(), p_device_id, 'reserve', credit_ms, jsonb_build_object('target_ms', new_target));
    end if;
  else
    update public.earntime_wallet_devices set allowance_target_ms = new_target, updated_at = now()
      where user_id = auth.uid() and device_id = p_device_id;
  end if;

  select coalesce(sum(reserved_ms), 0) into total_reserved
    from public.earntime_wallet_devices where user_id = auth.uid();
  total_wallet := wallet.shared_available_ms + total_reserved;
  insert into public.profiles(id, display_name, productive_focus_ms, wallet_remaining_ms)
    values (auth.uid(), 'EarnTime member', total_focus, device_wallet.reserved_ms)
    on conflict (id) do update set
      productive_focus_ms = excluded.productive_focus_ms,
      wallet_remaining_ms = excluded.wallet_remaining_ms,
      updated_at = now();
  update public.earntime_wallets set revision = revision + 1, updated_at = now()
    where user_id = auth.uid() returning revision into wallet_revision;

  return jsonb_build_object(
    'wallet_revision', wallet_revision,
    'shared_balance_ms', total_wallet,
    'shared_available_ms', wallet.shared_available_ms,
    'device_reserved_ms', device_wallet.reserved_ms,
    'allowance_target_ms', new_target,
    'productive_focus_ms', total_focus,
    'today_focus_ms', today_focus,
    'total_tracking_ms', total_tracking,
    'last_milestone_hours', last_milestone,
    'events', accepted_events
  );
end;
$$;
revoke all on function public.sync_earntime_shared_wallet(uuid, bigint, bigint, bigint, integer, bigint, jsonb) from public;
grant execute on function public.sync_earntime_shared_wallet(uuid, bigint, bigint, bigint, integer, bigint, jsonb) to authenticated;

-- New clients cannot submit a cumulative score. The score is derived from
-- the migration baseline plus idempotently accepted per-device focus events.
create or replace function public.sync_earntime_productive_profile(p_display_name text)
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare
  result jsonb;
  score bigint;
begin
  if auth.uid() is null then raise exception 'Sign in required'; end if;
  select coalesce(wallet.legacy_productive_focus_ms, profile.productive_focus_ms, 0)
      + coalesce(sum(activity.focus_ms), 0)
    into score
    from (select auth.uid() as user_id) as account_user
    left join public.earntime_wallets wallet on wallet.user_id = account_user.user_id
    left join public.profiles profile on profile.id = account_user.user_id
    left join public.earntime_activity_events activity on activity.user_id = account_user.user_id
    group by wallet.legacy_productive_focus_ms, profile.productive_focus_ms;
  insert into public.profiles as current_profile(id, display_name, productive_focus_ms)
    values (auth.uid(), coalesce(nullif(trim(p_display_name), ''), 'EarnTime member'), greatest(coalesce(score, 0), 0))
  on conflict (id) do update set
    display_name = excluded.display_name,
    productive_focus_ms = case when exists (
      select 1 from public.earntime_wallets wallet where wallet.user_id = auth.uid()
    ) then excluded.productive_focus_ms
      else greatest(current_profile.productive_focus_ms, excluded.productive_focus_ms) end,
    updated_at = now();
  select jsonb_build_object('id', id, 'productive_focus_ms', productive_focus_ms)
    into result from public.profiles where id = auth.uid();
  return result;
end;
$$;
revoke all on function public.sync_earntime_productive_profile(text) from public;
grant execute on function public.sync_earntime_productive_profile(text) to authenticated;

-- Push tokens remain private and are writable only for the authenticated device identity.
create or replace function public.register_earntime_study_push_token(p_device_id uuid, p_fcm_token text)
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
begin
  if auth.uid() is null then raise exception 'Sign in required'; end if;
  if p_device_id is null then raise exception 'Device ID is required'; end if;
  if p_fcm_token is null or char_length(p_fcm_token) not between 20 and 4096
      or p_fcm_token <> btrim(p_fcm_token) then
    raise exception 'Invalid study notification token';
  end if;

  -- A physical installation has one current account owner for its FCM token.
  delete from public.earntime_study_push_devices
    where fcm_token = p_fcm_token and (user_id <> auth.uid() or device_id <> p_device_id);
  insert into public.earntime_study_push_devices(user_id, device_id, fcm_token)
    values (auth.uid(), p_device_id, p_fcm_token)
    on conflict (user_id, device_id) do update set
      fcm_token = excluded.fcm_token,
      updated_at = now();
  return jsonb_build_object('registered', true);
end;
$$;
revoke all on function public.register_earntime_study_push_token(uuid, text) from public;
grant execute on function public.register_earntime_study_push_token(uuid, text) to authenticated;

create or replace function public.unregister_earntime_study_push_token(p_device_id uuid)
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare
  removed boolean;
begin
  if auth.uid() is null then raise exception 'Sign in required'; end if;
  if p_device_id is null then raise exception 'Device ID is required'; end if;
  delete from public.earntime_study_push_devices
    where user_id = auth.uid() and device_id = p_device_id;
  removed := found;
  return jsonb_build_object('removed', removed);
end;
$$;
revoke all on function public.unregister_earntime_study_push_token(uuid) from public;
grant execute on function public.unregister_earntime_study_push_token(uuid) to authenticated;

-- Only the trusted Edge Function's service role can inspect invite/device tokens or prune stale tokens.
grant select on public.earntime_study_invites, public.earntime_study_push_devices,
  public.group_members, public.groups, public.profiles to service_role;
grant delete on public.earntime_study_push_devices to service_role;

-- The recipient sees each invitation in-app; the Edge Function also sends FCM to opted-in devices.
create or replace function public.send_earntime_study_invite(p_group_id uuid, p_recipient_id uuid)
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare
  invite_id uuid;
  invite_created_at timestamptz;
begin
  if auth.uid() is null then raise exception 'Sign in required'; end if;
  if p_group_id is null or p_recipient_id is null or p_recipient_id = auth.uid() then
    raise exception 'Choose another member of this group';
  end if;
  if not exists (select 1 from public.group_members where group_id = p_group_id and user_id = auth.uid())
      or not exists (select 1 from public.group_members where group_id = p_group_id and user_id = p_recipient_id) then
    raise exception 'Both people must be members of the same group';
  end if;

  update public.earntime_study_invites set status = 'dismissed', responded_at = now()
    where group_id = p_group_id and sender_id = auth.uid() and recipient_id = p_recipient_id
      and status = 'pending' and created_at < now() - interval '14 days';
  insert into public.earntime_study_invites(group_id, sender_id, recipient_id)
    values (p_group_id, auth.uid(), p_recipient_id)
    on conflict (group_id, sender_id, recipient_id) where status = 'pending' do nothing
    returning id, created_at into invite_id, invite_created_at;
  if invite_id is null then
    select invitation.id, invitation.created_at into invite_id, invite_created_at
      from public.earntime_study_invites as invitation
      where invitation.group_id = p_group_id and invitation.sender_id = auth.uid()
        and invitation.recipient_id = p_recipient_id and invitation.status = 'pending';
  end if;
  return jsonb_build_object('invite_id', invite_id, 'created_at', invite_created_at, 'status', 'pending');
end;
$$;
revoke all on function public.send_earntime_study_invite(uuid, uuid) from public;
grant execute on function public.send_earntime_study_invite(uuid, uuid) to authenticated;

create or replace function public.list_earntime_study_invites()
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare
  invitations jsonb;
begin
  if auth.uid() is null then raise exception 'Sign in required'; end if;
  select coalesce(jsonb_agg(jsonb_build_object(
      'id', invitation.id,
      'group_id', invitation.group_id,
      'group_name', study_group.name,
      'sender_id', invitation.sender_id,
      'sender_name', coalesce(nullif(sender.display_name, ''), 'EarnTime friend'),
      'message', invitation.message,
      'created_at', invitation.created_at
    ) order by invitation.created_at desc), '[]'::jsonb)
    into invitations
    from public.earntime_study_invites as invitation
    join public.groups as study_group on study_group.id = invitation.group_id
    left join public.profiles as sender on sender.id = invitation.sender_id
    where invitation.recipient_id = auth.uid()
      and invitation.status = 'pending'
      and invitation.created_at >= now() - interval '14 days';
  return invitations;
end;
$$;
revoke all on function public.list_earntime_study_invites() from public;
grant execute on function public.list_earntime_study_invites() to authenticated;

create or replace function public.respond_earntime_study_invite(p_invite_id uuid, p_accept boolean)
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare
  next_status text;
begin
  if auth.uid() is null then raise exception 'Sign in required'; end if;
  if p_invite_id is null or p_accept is null then raise exception 'Invalid study invitation response'; end if;
  next_status := case when p_accept then 'accepted' else 'dismissed' end;
  update public.earntime_study_invites set status = next_status, responded_at = now()
    where id = p_invite_id and recipient_id = auth.uid() and status = 'pending';
  if not found then raise exception 'Study invitation is unavailable or already handled'; end if;
  return jsonb_build_object('status', next_status);
end;
$$;
revoke all on function public.respond_earntime_study_invite(uuid, boolean) from public;
grant execute on function public.respond_earntime_study_invite(uuid, boolean) to authenticated;

create or replace function public.is_earntime_group_member(p_group_id uuid)
returns boolean
language sql
stable
security definer
set search_path = public
as $$
  select exists (select 1 from public.group_members m where m.group_id = p_group_id and m.user_id = auth.uid());
$$;
revoke all on function public.is_earntime_group_member(uuid) from public;
grant execute on function public.is_earntime_group_member(uuid) to authenticated;

drop policy if exists "Group members can read shared app categories" on public.group_app_rules;
create policy "Group members can read shared app categories"
  on public.group_app_rules for select to authenticated using (public.is_earntime_group_member(group_id));
revoke insert, update, delete on public.group_app_rules from anon, authenticated;
grant select on public.group_app_rules to authenticated;

create or replace function public.sync_earntime_group_apps(p_group_id uuid, p_apps jsonb)
returns jsonb
language plpgsql
security definer
set search_path = public
as $$
declare shared_count integer;
begin
  if auth.uid() is null then raise exception 'Sign in required'; end if;
  if not public.is_earntime_group_member(p_group_id) then raise exception 'Join this group before sharing apps'; end if;
  if p_apps is null or jsonb_typeof(p_apps) <> 'array' then raise exception 'Invalid shared app list'; end if;
  shared_count := jsonb_array_length(p_apps);
  if shared_count > 500 or octet_length(p_apps::text) > 262144 then raise exception 'Shared app list is too large'; end if;
  if exists (
    select 1 from jsonb_array_elements(p_apps) as entry(item)
    where jsonb_typeof(entry.item) <> 'object'
      or coalesce(entry.item->>'package_name', '') !~ '^[A-Za-z0-9_]+([.][A-Za-z0-9_]+)+$'
      or char_length(coalesce(entry.item->>'app_name', '')) not between 1 and 160
      or coalesce(entry.item->>'category', '') not in ('productive', 'half')
  ) then raise exception 'Invalid shared app entry'; end if;

  delete from public.group_app_rules where group_id = p_group_id and user_id = auth.uid();
  insert into public.group_app_rules(group_id, user_id, package_name, app_name, category)
    select p_group_id, auth.uid(), entry.item->>'package_name', entry.item->>'app_name', entry.item->>'category'
    from jsonb_array_elements(p_apps) as entry(item);
  return jsonb_build_object('shared_app_count', shared_count);
end;
$$;
revoke all on function public.sync_earntime_group_apps(uuid, jsonb) from public;
grant execute on function public.sync_earntime_group_apps(uuid, jsonb) to authenticated;

drop policy if exists "Public groups and own groups are visible" on public.groups;
create policy "Public groups and own groups are visible"
  on public.groups for select to authenticated using (
    visibility = 'public' or created_by = auth.uid() or public.is_earntime_group_member(id)
  );
drop policy if exists "Signed in users create groups" on public.groups;
create policy "Signed in users create groups"
  on public.groups for insert to authenticated with check (created_by = auth.uid());

drop policy if exists "Members can read membership lists" on public.group_members;
create policy "Members can read membership lists"
  on public.group_members for select to authenticated using (
    user_id = auth.uid() or public.is_earntime_group_member(group_id)
  );
drop policy if exists "Join public groups or groups you created" on public.group_members;
create policy "Join public groups or groups you created"
  on public.group_members for insert to authenticated with check (
    user_id = auth.uid() and exists (
      select 1 from public.groups g where g.id = group_id
        and (g.visibility = 'public' or g.created_by = auth.uid())
    )
  );

create or replace function public.join_private_group(p_invite_code text)
returns void
language plpgsql
security definer
set search_path = public
as $$
declare target_group uuid;
begin
  if auth.uid() is null then raise exception 'Sign in required'; end if;
  select id into target_group from public.groups
    where upper(invite_code) = upper(trim(p_invite_code));
  if target_group is null then raise exception 'Invite code not found'; end if;
  insert into public.group_members(group_id, user_id) values (target_group, auth.uid())
    on conflict (group_id, user_id) do nothing;
  return;
end;
$$;
revoke all on function public.join_private_group(text) from public;
grant execute on function public.join_private_group(text) to authenticated;

create or replace function public.leave_earntime_group(p_group_id uuid)
returns void
language plpgsql
security definer
set search_path = public
as $$
begin
  if auth.uid() is null then raise exception 'Sign in required'; end if;
  if exists (
    select 1 from public.groups where id = p_group_id and created_by = auth.uid()
  ) then
    raise exception 'Group creators must delete their group instead of leaving it';
  end if;
  delete from public.group_members where group_id = p_group_id and user_id = auth.uid();
  if not found then raise exception 'You are not a member of this group'; end if;
  return;
end;
$$;
revoke all on function public.leave_earntime_group(uuid) from public;
grant execute on function public.leave_earntime_group(uuid) to authenticated;

create or replace function public.delete_earntime_group(p_group_id uuid)
returns void
language plpgsql
security definer
set search_path = public
as $$
begin
  if auth.uid() is null then raise exception 'Sign in required'; end if;
  delete from public.groups where id = p_group_id and created_by = auth.uid();
  if not found then raise exception 'Only the group creator can delete this group'; end if;
  return;
end;
$$;
revoke all on function public.delete_earntime_group(uuid) from public;
grant execute on function public.delete_earntime_group(uuid) to authenticated;

-- Expose only identity and group-safe scores; legacy total_on_ms is private.
revoke select, insert, update on public.profiles from anon, authenticated;
grant select (id, display_name, productive_focus_ms, wallet_remaining_ms) on public.profiles to authenticated;
grant select, insert on public.groups to authenticated;
grant select, insert on public.group_members to authenticated;

do $verify_earntime_schema$
begin
  if to_regclass('public.profiles') is null
      or to_regclass('public.earntime_state') is null
      or to_regclass('public.earntime_device_states') is null
      or to_regclass('public.earntime_wallets') is null
      or to_regclass('public.earntime_wallet_devices') is null
      or to_regclass('public.earntime_activity_events') is null
      or to_regclass('public.earntime_wallet_ledger') is null
      or to_regclass('public.groups') is null
      or to_regclass('public.group_members') is null
      or to_regclass('public.group_app_rules') is null
      or to_regclass('public.earntime_study_invites') is null
      or to_regclass('public.earntime_study_push_devices') is null
      or to_regprocedure('public.sync_earntime_state(jsonb,bigint)') is null
      or to_regprocedure('public.sync_earntime_device_state(uuid,jsonb,bigint)') is null
      or to_regprocedure('public.sync_earntime_shared_wallet(uuid,bigint,bigint,bigint,integer,bigint,jsonb)') is null
      or to_regprocedure('public.sync_earntime_productive_profile(text)') is null
      or to_regprocedure('public.sync_earntime_productive_profile(text,bigint)') is null
      or to_regprocedure('public.sync_earntime_group_apps(uuid,jsonb)') is null
      or to_regprocedure('public.register_earntime_study_push_token(uuid,text)') is null
      or to_regprocedure('public.unregister_earntime_study_push_token(uuid)') is null
      or to_regprocedure('public.send_earntime_study_invite(uuid,uuid)') is null
      or to_regprocedure('public.list_earntime_study_invites()') is null
      or to_regprocedure('public.respond_earntime_study_invite(uuid,boolean)') is null
      or to_regprocedure('public.join_private_group(text)') is null
      or to_regprocedure('public.leave_earntime_group(uuid)') is null
      or to_regprocedure('public.delete_earntime_group(uuid)') is null then
    raise exception 'EarnTime schema install incomplete: a required table or RPC is missing';
  end if;
end;
$verify_earntime_schema$;

notify pgrst, 'reload schema';
