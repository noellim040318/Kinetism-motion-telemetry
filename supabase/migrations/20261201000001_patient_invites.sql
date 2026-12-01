-- Kinetism patient invitations (development prototype, not a validated medical device).
--
-- PROPOSED MIGRATION. NOT APPLIED. Review before applying; apply to the
-- Kinetism-Dev project (reference jyibhybrxxvkwbhzxqmk) only after approval.
-- Nothing here has been run against any database.
--
-- Requires the first migration (20261130000001_kinetism_schema.sql) to be applied.
-- It creates new tables and functions and replaces one policy. It never updates
-- or deletes an existing row, and it does not alter an existing table.
--
-- Purpose
--   A physiotherapist registers a patient (public.patients, user_id empty). To let
--   that patient use their own login, the physiotherapist creates an invitation.
--   The patient signs up through Supabase Auth, enters the invitation code, and a
--   restricted function links the new login to the existing record.
--
-- Design rules
--   * The invitation token is generated in the database from a CSPRNG source
--     (gen_random_uuid): 96 random bits, shown once, never stored. Only the
--     SHA-256 hash is stored, and even the hash cannot be read through the API.
--   * Single use, expires after 7 days, at most one active invitation per patient
--     (creating a new one revokes the old one), revocable by the assigned
--     physiotherapist.
--   * Only the assigned physiotherapist can create or revoke an invitation.
--   * A claim never raises on a bad code: it records the failed attempt and
--     returns a status, so the attempt survives (an exception would roll the
--     record back). Failed claims are rate limited per account: 5 in 15 minutes
--     and 20 in 24 hours. There is deliberately NO global limit: with 96-bit codes
--     it adds no security, and it would let anyone lock every patient out.
--   * Claims by one account are serialised, and locks are always taken in the
--     same order (patient, then invitation), so two simultaneous claims of one
--     code cannot both succeed and cannot deadlock.
--   * An account can be linked to one patient record only (unique patients.user_id);
--     a patient record can be linked once; physiotherapist accounts cannot claim;
--     a record nobody is assigned to cannot be claimed.
--   * Every creation, replacement, revocation and claim is audit-logged.
--   * SECURITY DEFINER functions pin search_path, qualify every table, verify
--     the caller, and are executable by signed-in users only.
--   * A patient can no longer create their own (unassigned) patient record.

begin;

-- ===================================================================== tables

create table public.patient_invites (
  id          uuid primary key default gen_random_uuid(),
  patient_id  uuid not null references public.patients (id) on delete cascade,
  -- SHA-256 (hex) of the normalised token. Never the token itself.
  token_hash  text not null unique check (token_hash ~ '^[0-9a-f]{64}$'),
  created_by  uuid references public.profiles (id) on delete set null,
  created_at  timestamptz not null default now(),
  expires_at  timestamptz not null,
  status      text not null default 'active'
              check (status in ('active', 'claimed', 'revoked')),
  claimed_by  uuid references public.profiles (id) on delete set null,
  claimed_at  timestamptz,
  revoked_by  uuid references public.profiles (id) on delete set null,
  revoked_at  timestamptz,
  check (expires_at > created_at),
  check (
    (status = 'active'  and claimed_at is null and revoked_at is null)
    or (status = 'claimed' and claimed_at is not null)
    or (status = 'revoked' and revoked_at is not null)
  )
);
create unique index patient_invites_one_active
  on public.patient_invites (patient_id) where status = 'active';
create index patient_invites_patient_idx on public.patient_invites (patient_id, created_at desc);

-- Every failed claim attempt, for rate limiting. Written only by the claim
-- function. Old rows can be deleted by an administrator at any time.
create table public.patient_invite_attempts (
  id           bigint generated always as identity primary key,
  user_id      uuid not null references public.profiles (id) on delete cascade,
  attempted_at timestamptz not null default now(),
  succeeded    boolean not null
);
create index patient_invite_attempts_user_idx
  on public.patient_invite_attempts (user_id, attempted_at desc) where not succeeded;

-- Audit trail. Written only by the functions below.
create table public.patient_invite_audit (
  id          bigint generated always as identity primary key,
  invite_id   uuid references public.patient_invites (id) on delete set null,
  patient_id  uuid not null references public.patients (id) on delete cascade,
  actor_id    uuid references public.profiles (id) on delete set null,
  action      text not null check (action in ('created', 'revoked', 'claimed')),
  detail      jsonb,
  created_at  timestamptz not null default now()
);
create index patient_invite_audit_patient_idx
  on public.patient_invite_audit (patient_id, created_at desc);

-- ============================================================ privileges and RLS
-- Nothing is writable through the Data API. The token hash is not even readable.

revoke all on public.patient_invites         from public, anon, authenticated;
revoke all on public.patient_invite_attempts from public, anon, authenticated;
revoke all on public.patient_invite_audit    from public, anon, authenticated;

grant select (id, patient_id, created_by, created_at, expires_at, status,
              claimed_by, claimed_at, revoked_by, revoked_at)
  on public.patient_invites to authenticated;
grant select on public.patient_invite_audit to authenticated;

alter table public.patient_invites         enable row level security;
alter table public.patient_invite_attempts enable row level security;
alter table public.patient_invite_audit    enable row level security;

create policy invites_select on public.patient_invites for select to authenticated
  using (public.is_assigned_physio(patient_id));
create policy invite_audit_select on public.patient_invite_audit for select to authenticated
  using (public.is_assigned_physio(patient_id));
-- patient_invite_attempts: no policy and no grant, so no API access at all.

-- =========================================================== patient self-creation
-- A patient used to be able to insert their own patient record (unassigned to any
-- physiotherapist). Records are now created by a physiotherapist, and the login
-- is linked with an invitation. Existing rows are not touched.

drop policy patients_insert on public.patients;
create policy patients_insert on public.patients for insert to authenticated
  with check (
    created_by = (select auth.uid())
    and public.is_physio()
    and user_id is null);

-- ================================================================== functions

-- Create an invitation (returns the token once). Revokes any older active one.
-- Lock order: patient row, then invitation rows (the same as claim).
create function public.create_patient_invite(p_patient uuid)
returns jsonb language plpgsql security definer set search_path = ''
as $$
declare
  uid     uuid := (select auth.uid());
  raw     text;
  shown   text;
  v_id    uuid;
  v_until timestamptz := now() + interval '7 days';
begin
  if uid is null then
    raise exception 'sign in required' using errcode = '28000';
  end if;
  if not public.is_assigned_physio(p_patient) then
    raise exception 'not allowed' using errcode = '42501';
  end if;
  perform 1 from public.patients where id = p_patient and user_id is null for update;
  if not found then
    raise exception 'this patient already has a login' using errcode = '23514';
  end if;
  if (select count(*) from public.patient_invites
       where patient_id = p_patient and created_at > now() - interval '1 day') >= 10 then
    raise exception 'too many invitations today' using errcode = '54000';
  end if;

  with old as (
    update public.patient_invites
       set status = 'revoked', revoked_at = now(), revoked_by = uid
     where patient_id = p_patient and status = 'active'
    returning id
  )
  insert into public.patient_invite_audit (invite_id, patient_id, actor_id, action, detail)
  select id, p_patient, uid, 'revoked', jsonb_build_object('reason', 'replaced') from old;

  -- 24 hex characters = 96 random bits (the first 12 characters of a version 4
  -- uuid are all random).
  raw := upper(substr(replace(gen_random_uuid()::text, '-', ''), 1, 12)
            || substr(replace(gen_random_uuid()::text, '-', ''), 1, 12));
  shown := trim(trailing '-' from regexp_replace(raw, '(.{4})', '\1-', 'g'));

  insert into public.patient_invites (patient_id, token_hash, created_by, expires_at)
  values (p_patient, encode(sha256(convert_to(raw, 'UTF8')), 'hex'), uid, v_until)
  returning id into v_id;
  insert into public.patient_invite_audit (invite_id, patient_id, actor_id, action, detail)
  values (v_id, p_patient, uid, 'created', jsonb_build_object('expires_at', v_until));

  return jsonb_build_object('invite_id', v_id, 'token', shown, 'expires_at', v_until);
end;
$$;

-- Revoke the active invitation of a patient. Returns how many were revoked.
-- It touches invitation rows only, so it cannot deadlock with create or claim.
create function public.revoke_patient_invite(p_patient uuid)
returns integer language plpgsql security definer set search_path = ''
as $$
declare
  uid uuid := (select auth.uid());
  n   integer;
begin
  if uid is null then
    raise exception 'sign in required' using errcode = '28000';
  end if;
  if not public.is_assigned_physio(p_patient) then
    raise exception 'not allowed' using errcode = '42501';
  end if;
  with old as (
    update public.patient_invites
       set status = 'revoked', revoked_at = now(), revoked_by = uid
     where patient_id = p_patient and status = 'active'
    returning id
  ), logged as (
    insert into public.patient_invite_audit (invite_id, patient_id, actor_id, action, detail)
    select id, p_patient, uid, 'revoked', jsonb_build_object('reason', 'revoked')
      from old
    returning 1
  )
  select count(*) into n from logged;
  return n;
end;
$$;

-- Link the signed-in patient login to the record the invitation was made for.
-- Returns {"status": ...}: ok | invalid | locked | already_linked | not_allowed.
-- A wrong, expired, used or revoked code is always just "invalid".
create function public.claim_patient_invite(p_token text)
returns jsonb language plpgsql security definer set search_path = ''
as $$
declare
  uid       uuid := (select auth.uid());
  norm      text;
  v_hash    text;
  v_patient uuid;
  inv       public.patient_invites%rowtype;
  pat       public.patients%rowtype;
begin
  if uid is null then
    raise exception 'sign in required' using errcode = '28000';
  end if;
  if public.is_physio() then
    return jsonb_build_object('status', 'not_allowed');
  end if;

  -- One claim at a time per account: the limits below cannot be beaten by
  -- parallel guesses, and one account cannot link two records at once.
  perform pg_catalog.pg_advisory_xact_lock(pg_catalog.hashtextextended(uid::text, 0));

  if exists (select 1 from public.patients where user_id = uid) then
    return jsonb_build_object('status', 'already_linked');
  end if;
  -- Rate limit per account: 5 failures in 15 minutes, 20 in 24 hours.
  if (select count(*) from public.patient_invite_attempts
       where user_id = uid and not succeeded
         and attempted_at > now() - interval '15 minutes') >= 5
     or (select count(*) from public.patient_invite_attempts
          where user_id = uid and not succeeded
            and attempted_at > now() - interval '24 hours') >= 20 then
    return jsonb_build_object('status', 'locked');
  end if;

  norm := upper(regexp_replace(coalesce(p_token, ''), '[^0-9A-Za-z]', '', 'g'));
  if norm !~ '^[0-9A-F]{24}$' then
    insert into public.patient_invite_attempts (user_id, succeeded) values (uid, false);
    return jsonb_build_object('status', 'invalid');
  end if;
  v_hash := encode(sha256(convert_to(norm, 'UTF8')), 'hex');

  -- Find the record without locking, then lock in the fixed order: patient, then
  -- invitation, and check everything again under the locks.
  select patient_id into v_patient from public.patient_invites where token_hash = v_hash;
  if not found then
    insert into public.patient_invite_attempts (user_id, succeeded) values (uid, false);
    return jsonb_build_object('status', 'invalid');
  end if;
  select * into pat from public.patients where id = v_patient for update;
  select * into inv from public.patient_invites where token_hash = v_hash for update;
  if pat.id is null
     or inv.id is null
     or inv.status <> 'active'
     or inv.expires_at <= now()
     or pat.user_id is not null
     -- a record that no physiotherapist looks after is not claimable
     or not exists (select 1 from public.physio_patient_assignments a
                     where a.patient_id = pat.id and a.active) then
    insert into public.patient_invite_attempts (user_id, succeeded) values (uid, false);
    return jsonb_build_object('status', 'invalid');
  end if;

  -- The function owner is not an API role, so patients_guard allows this change.
  update public.patients set user_id = uid where id = pat.id;
  update public.patient_invites
     set status = 'claimed', claimed_by = uid, claimed_at = now()
   where id = inv.id;
  insert into public.patient_invite_audit (invite_id, patient_id, actor_id, action)
  values (inv.id, pat.id, uid, 'claimed');
  insert into public.patient_invite_attempts (user_id, succeeded) values (uid, true);

  return jsonb_build_object('status', 'ok', 'patient_id', pat.id);
end;
$$;

-- Only signed-in users may call these; the functions check who they are.
revoke all on function public.create_patient_invite(uuid) from public, anon;
revoke all on function public.revoke_patient_invite(uuid) from public, anon;
revoke all on function public.claim_patient_invite(text)  from public, anon;
grant execute on function public.create_patient_invite(uuid) to authenticated;
grant execute on function public.revoke_patient_invite(uuid) to authenticated;
grant execute on function public.claim_patient_invite(text)  to authenticated;

commit;
