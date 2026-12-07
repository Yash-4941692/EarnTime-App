-- Run once in Supabase Dashboard > SQL Editor for EarnTime's Google-authenticated groups.
create extension if not exists pgcrypto;

create table if not exists public.profiles (
  id uuid primary key references auth.users(id) on delete cascade,
  display_name text not null default 'EarnTime member',
  total_on_ms bigint not null default 0 check (total_on_ms >= 0),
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

alter table public.profiles enable row level security;
alter table public.groups enable row level security;
alter table public.group_members enable row level security;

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

grant select, insert, update on public.profiles to authenticated;
grant select, insert on public.groups to authenticated;
grant select, insert on public.group_members to authenticated;
