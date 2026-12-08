-- REQUIRED INSTALL: run this entire file, in order, in Supabase Dashboard > SQL Editor.
-- It creates account backup sync, groups, app-sharing, and productive leaderboard objects.
-- Safe to re-run after partial or previous installs.
create extension if not exists pgcrypto;

create table if not exists public.profiles (
  id uuid primary key references auth.users(id) on delete cascade,
  display_name text not null default 'EarnTime member',
  total_on_ms bigint not null default 0 check (total_on_ms >= 0),
  productive_focus_ms bigint not null default 0 check (productive_focus_ms >= 0),
  updated_at timestamptz not null default now()
);

-- Existing installations may already have profiles without the productive-time score.
alter table public.profiles add column if not exists productive_focus_ms bigint not null default 0;
alter table public.profiles drop constraint if exists profiles_productive_focus_ms_check;
alter table public.profiles add constraint profiles_productive_focus_ms_check check (productive_focus_ms >= 0);

-- Full, account-bound app state. The RPC below applies only snapshots with a newer
-- state_updated_at_ms, so an offline/stale device cannot clobber newer cloud data.
create table if not exists public.earntime_state (
  user_id uuid primary key references auth.users(id) on delete cascade,
  state jsonb not null default '{}'::jsonb check (jsonb_typeof(state) = 'object'),
  state_updated_at_ms bigint not null default 0 check (state_updated_at_ms between 0 and 32503680000000),
  updated_at timestamptz not null default now()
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
  package_name text not null check (package_name ~ '^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$'),
  app_name text not null check (char_length(app_name) between 1 and 160),
  category text not null check (category in ('productive', 'half')),
  updated_at timestamptz not null default now(),
  primary key (group_id, user_id, package_name),
  foreign key (group_id, user_id) references public.group_members(group_id, user_id) on delete cascade
);

alter table public.profiles enable row level security;
alter table public.earntime_state enable row level security;
alter table public.groups enable row level security;
alter table public.group_members enable row level security;
alter table public.group_app_rules enable row level security;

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
declare result jsonb;
begin
  if auth.uid() is null then raise exception 'Sign in required'; end if;
  insert into public.profiles as current_profile(id, display_name, productive_focus_ms)
    values (auth.uid(), coalesce(nullif(trim(p_display_name), ''), 'EarnTime member'), greatest(coalesce(p_productive_focus_ms, 0), 0))
  on conflict (id) do update set
    display_name = excluded.display_name,
    productive_focus_ms = greatest(current_profile.productive_focus_ms, excluded.productive_focus_ms),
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
      or coalesce(entry.item->>'package_name', '') !~ '^[A-Za-z0-9_]+(\.[A-Za-z0-9_]+)+$'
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

-- Expose only identity and the productive-focus score to clients; legacy total_on_ms is private.
revoke select, insert, update on public.profiles from anon, authenticated;
grant select (id, display_name, productive_focus_ms) on public.profiles to authenticated;
grant select, insert on public.groups to authenticated;
grant select, insert on public.group_members to authenticated;

do $verify_earntime_schema$
begin
  if to_regclass('public.profiles') is null
      or to_regclass('public.earntime_state') is null
      or to_regclass('public.groups') is null
      or to_regclass('public.group_members') is null
      or to_regclass('public.group_app_rules') is null
      or to_regprocedure('public.sync_earntime_state(jsonb,bigint)') is null
      or to_regprocedure('public.sync_earntime_productive_profile(text,bigint)') is null
      or to_regprocedure('public.sync_earntime_group_apps(uuid,jsonb)') is null
      or to_regprocedure('public.join_private_group(text)') is null
      or to_regprocedure('public.leave_earntime_group(uuid)') is null
      or to_regprocedure('public.delete_earntime_group(uuid)') is null then
    raise exception 'EarnTime schema install incomplete: a required table or RPC is missing';
  end if;
end;
$verify_earntime_schema$;

notify pgrst, 'reload schema';
