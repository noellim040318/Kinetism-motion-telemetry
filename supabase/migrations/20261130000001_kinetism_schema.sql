-- Kinetism backend schema (development prototype, not a validated medical device).
--
-- PROPOSED MIGRATION. Review before applying. Nothing here has been run against
-- any database. Apply with the Supabase CLI (`supabase db push`) or paste into
-- the SQL editor of the Kinetism-Dev project only after approval.
--
-- Design rules
--   * Clinician-confirmed MMT grade, provisional automatic grade and exercise
--     level are separate columns. Shoulder and elbow are separate rows.
--   * Clinical grade 0 and 1 are stored as given; exercise_level groups them.
--   * Roles live in public.profiles. A signup always becomes `patient`; the
--     `physiotherapist` role and therapist-patient assignments can only be set
--     by a project admin (SQL editor / service role), never through the API.
--   * Every table has RLS and explicit minimal GRANTs (the Data API does not
--     expose new tables automatically in new projects).
--   * Approval is enforced here: a game session can only be saved against an
--     item of a currently valid, approved plan of that patient.
--   * Retried uploads are idempotent through the client_id unique keys.

-- ===================================================================== tables

create table public.profiles (
  id          uuid primary key references auth.users (id) on delete cascade,
  role        text not null default 'patient'
              check (role in ('patient', 'physiotherapist')),
  full_name   text not null default '' check (char_length(full_name) <= 200),
  created_at  timestamptz not null default now(),
  updated_at  timestamptz not null default now()
);

create table public.patients (
  id                      uuid primary key default gen_random_uuid(),
  -- Login of the patient. Linked by a project admin; null until then.
  user_id                 uuid unique references public.profiles (id) on delete set null,
  patient_code            text not null unique
                          check (char_length(patient_code) between 1 and 40),
  full_name               text not null check (char_length(full_name) between 1 and 200),
  affected_side           text check (affected_side in ('left', 'right')),
  bicep_circumference_cm  numeric(5, 1) check (bicep_circumference_cm > 0 and bicep_circumference_cm < 300),
  forearm_circumference_cm numeric(5, 1) check (forearm_circumference_cm > 0 and forearm_circumference_cm < 300),
  arm_length_cm           numeric(5, 1) check (arm_length_cm > 0 and arm_length_cm < 300),
  clinical_notes          text check (char_length(clinical_notes) <= 5000),
  created_by              uuid references public.profiles (id) on delete set null,
  created_at              timestamptz not null default now(),
  updated_at              timestamptz not null default now()
);

create table public.physio_patient_assignments (
  id          uuid primary key default gen_random_uuid(),
  physio_id   uuid not null references public.profiles (id) on delete cascade,
  patient_id  uuid not null references public.patients (id) on delete cascade,
  active      boolean not null default true,
  assigned_at timestamptz not null default now(),
  ended_at    timestamptz,
  unique (physio_id, patient_id)
);
create index physio_patient_assignments_patient_idx
  on public.physio_patient_assignments (patient_id) where active;

create table public.mmt_assessments (
  id                 uuid primary key default gen_random_uuid(),
  -- Idempotency key generated on the device, so a retried upload cannot duplicate.
  client_id          text not null unique check (char_length(client_id) between 1 and 80),
  patient_id         uuid not null references public.patients (id) on delete cascade,
  side               text not null check (side in ('left', 'right')),
  movement           text not null check (movement in ('shoulder_abduction', 'elbow_flexion')),
  assessed_at        timestamptz not null default now(),
  test_position      text not null default 'unspecified'
                     check (test_position in ('gravity_minimized', 'against_gravity',
                                              'supervised_resistance', 'unspecified')),
  -- Provisional automatic estimate (rule-based prototype; not clinically validated).
  provisional_grade  smallint check (provisional_grade between 0 and 5),
  grading_method     text not null default 'rule_based',
  grading_version    text not null default 'unversioned',
  -- Authoritative clinician-confirmed grade.
  status             text not null default 'provisional'
                     check (status in ('provisional', 'confirmed')),
  clinical_grade     smallint check (clinical_grade between 0 and 5),
  -- Only where the clinical protocol defines them (grades 2 to 4 here).
  clinical_modifier  text check (clinical_modifier in ('minus', 'plus')),
  confirmed_by       uuid references public.profiles (id) on delete set null,
  confirmed_at       timestamptz,
  clinician_notes    text check (char_length(clinician_notes) <= 5000),
  -- Exercise recommendation level, kept apart from the clinical grade:
  -- 1 = grades 0-1, 2, 3, 4 = grades 4-5.
  exercise_level     smallint check (exercise_level between 1 and 4),
  recorded_by        uuid not null default auth.uid() references public.profiles (id),
  created_at         timestamptz not null default now(),
  check (clinical_modifier is null or clinical_grade between 2 and 4),
  check (
    (status = 'provisional' and clinical_grade is null and clinical_modifier is null
       and confirmed_by is null and confirmed_at is null)
    or
    (status = 'confirmed' and clinical_grade is not null
       and confirmed_by is not null and confirmed_at is not null)
  )
);
create index mmt_assessments_patient_idx
  on public.mmt_assessments (patient_id, movement, side, assessed_at desc);

create table public.movement_measurements (
  id                  uuid primary key default gen_random_uuid(),
  client_id           text not null unique check (char_length(client_id) between 1 and 80),
  patient_id          uuid not null references public.patients (id) on delete cascade,
  assessment_id       uuid references public.mmt_assessments (id) on delete set null,
  movement            text not null check (movement in ('shoulder_abduction', 'elbow_flexion')),
  side                text not null check (side in ('left', 'right')),
  peak_angle_deg      numeric(6, 2) check (peak_angle_deg between -180 and 360),
  rom_deg             numeric(6, 2) check (rom_deg between 0 and 360),
  duration_s          numeric(8, 2) check (duration_s >= 0),
  sensor_quality      text not null default 'unknown'
                      check (sensor_quality in ('good', 'degraded', 'poor', 'unknown')),
  -- Simulator data is stored only if labelled; screens must show the label.
  data_source         text not null default 'live' check (data_source in ('live', 'simulator')),
  test_position       text not null default 'unspecified'
                      check (test_position in ('gravity_minimized', 'against_gravity',
                                               'supervised_resistance', 'unspecified')),
  -- Computed from angle and arm size, never measured. Not clinically validated.
  torque_estimate_nm  numeric(8, 3),
  torque_method       text,
  recorded_at         timestamptz not null default now(),
  created_at          timestamptz not null default now(),
  check (torque_estimate_nm is null or torque_method is not null)
);
create index movement_measurements_patient_idx
  on public.movement_measurements (patient_id, movement, recorded_at desc);

create table public.exercise_plans (
  id              uuid primary key default gen_random_uuid(),
  patient_id      uuid not null references public.patients (id) on delete cascade,
  version         integer not null,
  status          text not null default 'pending'
                  check (status in ('pending', 'approved', 'rejected',
                                    'changes_requested', 'expired')),
  rationale       text check (char_length(rationale) <= 5000),
  proposed_by     uuid not null default auth.uid() references public.profiles (id),
  decided_by      uuid references public.profiles (id) on delete set null,
  decided_at      timestamptz,
  decision_notes  text check (char_length(decision_notes) <= 5000),
  valid_from      timestamptz,
  valid_until     timestamptz,
  created_at      timestamptz not null default now(),
  updated_at      timestamptz not null default now(),
  unique (patient_id, version),
  check (valid_until is null or valid_from is null or valid_until > valid_from)
);
create index exercise_plans_patient_idx on public.exercise_plans (patient_id, status);

create table public.exercise_plan_items (
  id                    uuid primary key default gen_random_uuid(),
  plan_id               uuid not null references public.exercise_plans (id) on delete cascade,
  exercise_key          text not null check (char_length(exercise_key) between 1 and 60),
  exercise_level        smallint not null check (exercise_level between 1 and 4),
  assistance_mode       text not null
                        check (assistance_mode in ('passive', 'active_assisted', 'active',
                                                   'supervised_resistance')),
  prescribed_sets       smallint check (prescribed_sets between 1 and 50),
  prescribed_reps       smallint check (prescribed_reps between 1 and 500),
  prescribed_duration_s integer check (prescribed_duration_s between 1 and 7200),
  rom_min_deg           numeric(6, 2),
  rom_max_deg           numeric(6, 2),
  -- Therapist-configured only. The app never adds load or progression itself.
  resistance_note       text check (char_length(resistance_note) <= 1000),
  caregiver_required    boolean not null default false,
  caregiver_instructions text check (char_length(caregiver_instructions) <= 5000),
  rationale             text check (char_length(rationale) <= 2000),
  created_at            timestamptz not null default now(),
  check (rom_min_deg is null or rom_max_deg is null or rom_max_deg >= rom_min_deg),
  check (assistance_mode <> 'passive' or caregiver_required)
);
create index exercise_plan_items_plan_idx on public.exercise_plan_items (plan_id);

-- Audit trail of plan and item changes. Written only by triggers.
create table public.exercise_plan_audit (
  id          bigint generated always as identity primary key,
  plan_id     uuid not null references public.exercise_plans (id) on delete cascade,
  actor_id    uuid references public.profiles (id) on delete set null,
  action      text not null,
  from_status text,
  to_status   text,
  detail      jsonb,
  created_at  timestamptz not null default now()
);
create index exercise_plan_audit_plan_idx on public.exercise_plan_audit (plan_id, created_at);

create table public.game_sessions (
  id              uuid primary key default gen_random_uuid(),
  client_id       text not null unique check (char_length(client_id) between 1 and 80),
  patient_id      uuid not null references public.patients (id) on delete cascade,
  -- Required: a session only exists for an approved, valid plan item.
  plan_item_id    uuid not null references public.exercise_plan_items (id),
  game_name       text not null,
  exercise_key    text not null,
  assistance_mode text not null
                  check (assistance_mode in ('passive', 'active_assisted', 'active',
                                             'supervised_resistance')),
  reps            integer not null default 0 check (reps >= 0),
  clean_reps      integer not null default 0 check (clean_reps >= 0),
  duration_s      numeric(8, 2) not null default 0 check (duration_s >= 0),
  max_angle_deg   numeric(6, 2),
  rom_deg         numeric(6, 2) check (rom_deg between 0 and 360),
  -- Spatial path quality and forearm rotation are scored separately.
  spatial_score   numeric(5, 2) check (spatial_score between 0 and 100),
  rotation_score  numeric(5, 2) check (rotation_score between 0 and 100),
  game_score      numeric(5, 2) check (game_score between 0 and 100),
  results         jsonb not null default '{}'::jsonb,
  data_source     text not null default 'live' check (data_source in ('live', 'simulator')),
  recorded_at     timestamptz not null default now(),
  created_at      timestamptz not null default now()
);
create index game_sessions_patient_idx on public.game_sessions (patient_id, recorded_at desc);

create table public.messages (
  id           uuid primary key default gen_random_uuid(),
  client_id    text not null unique check (char_length(client_id) between 1 and 80),
  patient_id   uuid not null references public.patients (id) on delete cascade,
  sender_id    uuid not null default auth.uid() references public.profiles (id) on delete cascade,
  recipient_id uuid not null references public.profiles (id) on delete cascade,
  body         text not null check (char_length(body) between 1 and 4000),
  created_at   timestamptz not null default now(),
  read_at      timestamptz
);
create index messages_recipient_idx on public.messages (recipient_id, created_at desc);
create index messages_patient_idx on public.messages (patient_id, created_at desc);

create table public.notifications (
  id            uuid primary key default gen_random_uuid(),
  recipient_id  uuid not null references public.profiles (id) on delete cascade,
  patient_id    uuid references public.patients (id) on delete cascade,
  type          text not null
                check (type in ('plan_pending', 'approval_decision', 'plan_change',
                                'reminder', 'message')),
  related_table text,
  related_id    uuid,
  body          text check (char_length(body) <= 1000),
  created_at    timestamptz not null default now(),
  read_at       timestamptz
);
create index notifications_recipient_idx on public.notifications (recipient_id, created_at desc);

-- ============================================================ helper functions
-- SECURITY DEFINER so policies can look at assignments without recursing
-- through RLS. search_path is pinned; all names are schema-qualified.

create function public.is_physio()
returns boolean language sql stable security definer set search_path = ''
as $$
  select exists (select 1 from public.profiles p
                 where p.id = (select auth.uid()) and p.role = 'physiotherapist');
$$;

create function public.is_own_patient(p_patient uuid)
returns boolean language sql stable security definer set search_path = ''
as $$
  select exists (select 1 from public.patients pt
                 where pt.id = p_patient and pt.user_id = (select auth.uid()));
$$;

create function public.is_assigned_physio(p_patient uuid)
returns boolean language sql stable security definer set search_path = ''
as $$
  select public.is_physio() and exists (
    select 1 from public.physio_patient_assignments a
    where a.patient_id = p_patient and a.physio_id = (select auth.uid()) and a.active);
$$;

create function public.can_access_patient(p_patient uuid)
returns boolean language sql stable security definer set search_path = ''
as $$
  select public.is_own_patient(p_patient) or public.is_assigned_physio(p_patient);
$$;

create function public.can_view_profile(p_profile uuid)
returns boolean language sql stable security definer set search_path = ''
as $$
  select p_profile = (select auth.uid())
      -- a physio sees the logins of their assigned patients
      or exists (select 1 from public.patients pt
                 join public.physio_patient_assignments a on a.patient_id = pt.id and a.active
                 where pt.user_id = p_profile and a.physio_id = (select auth.uid()))
      -- a patient sees their assigned physios
      or exists (select 1 from public.physio_patient_assignments a
                 join public.patients pt on pt.id = a.patient_id
                 where a.physio_id = p_profile and a.active
                   and pt.user_id = (select auth.uid()));
$$;

create function public.plan_patient(p_plan uuid)
returns uuid language sql stable security definer set search_path = ''
as $$ select patient_id from public.exercise_plans where id = p_plan; $$;

create function public.plan_status(p_plan uuid)
returns text language sql stable security definer set search_path = ''
as $$ select status from public.exercise_plans where id = p_plan; $$;

create function public.plan_proposed_by(p_plan uuid)
returns uuid language sql stable security definer set search_path = ''
as $$ select proposed_by from public.exercise_plans where id = p_plan; $$;

create function public.patient_user(p_patient uuid)
returns uuid language sql stable security definer set search_path = ''
as $$ select user_id from public.patients where id = p_patient; $$;

-- True when this item belongs to a currently valid, approved plan of the patient.
create function public.item_is_playable(p_item uuid, p_patient uuid)
returns boolean language sql stable security definer set search_path = ''
as $$
  select exists (
    select 1 from public.exercise_plan_items i
    join public.exercise_plans p on p.id = i.plan_id
    where i.id = p_item and p.patient_id = p_patient and p.status = 'approved'
      and (p.valid_from is null or p.valid_from <= now())
      and (p.valid_until is null or p.valid_until > now()));
$$;

-- Maps a clinical grade to an exercise level (0 and 1 share level 1).
create function public.exercise_level_for_grade(p_grade smallint)
returns smallint language sql immutable set search_path = ''
as $$
  select case when p_grade is null then null
              when p_grade <= 1 then 1 when p_grade = 2 then 2
              when p_grade = 3 then 3 else 4 end::smallint;
$$;

-- ===================================================================== triggers

create function public.touch_updated_at()
returns trigger language plpgsql set search_path = ''
as $$ begin new.updated_at := now(); return new; end; $$;

create trigger profiles_touch before update on public.profiles
  for each row execute function public.touch_updated_at();
create trigger patients_touch before update on public.patients
  for each row execute function public.touch_updated_at();
create trigger exercise_plans_touch before update on public.exercise_plans
  for each row execute function public.touch_updated_at();

-- Every new login is a patient. Metadata can never choose the role.
create function public.handle_new_user()
returns trigger language plpgsql security definer set search_path = ''
as $$
begin
  insert into public.profiles (id, role, full_name)
  values (new.id, 'patient',
          left(coalesce(new.raw_user_meta_data ->> 'full_name', ''), 200));
  return new;
end;
$$;
create trigger on_auth_user_created after insert on auth.users
  for each row execute function public.handle_new_user();

-- Roles cannot change through the API (no UPDATE grant on role either).
create function public.profiles_guard()
returns trigger language plpgsql set search_path = ''
as $$
begin
  if new.role is distinct from old.role and current_user in ('authenticated', 'anon') then
    raise exception 'role cannot be changed' using errcode = '42501';
  end if;
  return new;
end;
$$;
create trigger profiles_guard before update on public.profiles
  for each row execute function public.profiles_guard();

create function public.patients_guard()
returns trigger language plpgsql set search_path = ''
as $$
begin
  if current_user in ('authenticated', 'anon') then
    if new.user_id is distinct from old.user_id
       or new.patient_code is distinct from old.patient_code
       or new.created_by is distinct from old.created_by then
      raise exception 'patient link and code cannot be changed' using errcode = '42501';
    end if;
    if new.clinical_notes is distinct from old.clinical_notes and not public.is_physio() then
      raise exception 'only a physiotherapist edits clinical notes' using errcode = '42501';
    end if;
  end if;
  return new;
end;
$$;
create trigger patients_guard before update on public.patients
  for each row execute function public.patients_guard();

-- A physiotherapist who registers a patient is assigned to that patient.
create function public.patients_auto_assign()
returns trigger language plpgsql security definer set search_path = ''
as $$
begin
  if public.is_physio() then
    insert into public.physio_patient_assignments (physio_id, patient_id)
    values ((select auth.uid()), new.id)
    on conflict do nothing;
  end if;
  return new;
end;
$$;
create trigger patients_auto_assign after insert on public.patients
  for each row execute function public.patients_auto_assign();

-- Assessments: confirmation time is set by the server, never by the client, and
-- the measured facts of a stored assessment cannot be rewritten.
create function public.mmt_assessments_guard()
returns trigger language plpgsql set search_path = ''
as $$
begin
  if tg_op = 'INSERT' then
    if new.status = 'confirmed' then new.confirmed_at := now(); end if;
  else
    if new.patient_id is distinct from old.patient_id
       or new.client_id is distinct from old.client_id
       or new.side is distinct from old.side
       or new.movement is distinct from old.movement
       or new.assessed_at is distinct from old.assessed_at
       or new.test_position is distinct from old.test_position
       or new.provisional_grade is distinct from old.provisional_grade
       or new.grading_method is distinct from old.grading_method
       or new.grading_version is distinct from old.grading_version
       or new.recorded_by is distinct from old.recorded_by then
      raise exception 'recorded assessment data is immutable' using errcode = '42501';
    end if;
    if new.status = 'confirmed' then
      new.confirmed_at := now();
      new.confirmed_by := (select auth.uid());
    end if;
  end if;
  if new.status = 'confirmed' and new.exercise_level is null then
    new.exercise_level := public.exercise_level_for_grade(new.clinical_grade);
  end if;
  return new;
end;
$$;
create trigger mmt_assessments_guard before insert or update on public.mmt_assessments
  for each row execute function public.mmt_assessments_guard();

-- Plans: version numbers, allowed status transitions, who decided and when.
create function public.exercise_plans_guard()
returns trigger language plpgsql security definer set search_path = ''
as $$
begin
  if tg_op = 'INSERT' then
    select coalesce(max(version), 0) + 1 into new.version
      from public.exercise_plans where patient_id = new.patient_id;
    new.status := 'pending';
    new.decided_by := null; new.decided_at := null;
    new.valid_from := null; new.valid_until := null;
    return new;
  end if;

  if new.patient_id is distinct from old.patient_id
     or new.version is distinct from old.version
     or new.proposed_by is distinct from old.proposed_by
     or new.rationale is distinct from old.rationale then
    raise exception 'plan identity is immutable' using errcode = '42501';
  end if;
  if new.status is distinct from old.status then
    if not ((old.status = 'pending'
             and new.status in ('approved', 'rejected', 'changes_requested'))
            or (old.status = 'approved' and new.status = 'expired')) then
      raise exception 'plan cannot go from % to %', old.status, new.status
        using errcode = '23514';
    end if;
    new.decided_by := (select auth.uid());
    new.decided_at := now();
    if new.status = 'approved' then
      if not exists (select 1 from public.exercise_plan_items where plan_id = new.id) then
        raise exception 'a plan without exercises cannot be approved' using errcode = '23514';
      end if;
      new.valid_from := coalesce(new.valid_from, now());
      new.valid_until := coalesce(new.valid_until, new.valid_from + interval '90 days');
    end if;
  elsif old.status <> 'pending'
        and (new.valid_from is distinct from old.valid_from
             or new.valid_until is distinct from old.valid_until
             or new.decision_notes is distinct from old.decision_notes) then
    raise exception 'a decided plan is immutable' using errcode = '23514';
  end if;
  return new;
end;
$$;
create trigger exercise_plans_guard before insert or update on public.exercise_plans
  for each row execute function public.exercise_plans_guard();

-- Audit and notifications for plans.
create function public.exercise_plans_after()
returns trigger language plpgsql security definer set search_path = ''
as $$
declare
  physio record;
  patient_login uuid;
begin
  if tg_op = 'INSERT' then
    insert into public.exercise_plan_audit (plan_id, actor_id, action, to_status)
    values (new.id, (select auth.uid()), 'proposed', new.status);
    for physio in
      select a.physio_id from public.physio_patient_assignments a
      where a.patient_id = new.patient_id and a.active
    loop
      insert into public.notifications (recipient_id, patient_id, type, related_table, related_id)
      values (physio.physio_id, new.patient_id, 'plan_pending', 'exercise_plans', new.id);
    end loop;
  elsif new.status is distinct from old.status then
    insert into public.exercise_plan_audit
      (plan_id, actor_id, action, from_status, to_status, detail)
    values (new.id, (select auth.uid()), 'status_changed', old.status, new.status,
            jsonb_build_object('notes', new.decision_notes,
                               'valid_until', new.valid_until));
    patient_login := (select user_id from public.patients where id = new.patient_id);
    if patient_login is not null and old.status = 'pending' then
      insert into public.notifications (recipient_id, patient_id, type, related_table, related_id)
      values (patient_login, new.patient_id, 'approval_decision', 'exercise_plans', new.id);
    end if;
    -- A newly approved plan replaces the previous approved one.
    if new.status = 'approved' then
      update public.exercise_plans
         set status = 'expired'
       where patient_id = new.patient_id and status = 'approved' and id <> new.id;
    end if;
  end if;
  return null;
end;
$$;
create trigger exercise_plans_after after insert or update on public.exercise_plans
  for each row execute function public.exercise_plans_after();

-- Items freeze once the plan is decided; every change is audited.
create function public.exercise_plan_items_guard()
returns trigger language plpgsql security definer set search_path = ''
as $$
declare
  target_plan uuid := coalesce(new.plan_id, old.plan_id);
  current_status text := (select status from public.exercise_plans where id = target_plan);
begin
  -- Admin SQL (no API login) may still cascade-delete a patient's data.
  if (select auth.uid()) is null then
    return coalesce(new, old);
  end if;
  if current_status is distinct from 'pending' then
    raise exception 'items of a % plan cannot change', current_status using errcode = '23514';
  end if;
  insert into public.exercise_plan_audit (plan_id, actor_id, action, detail)
  values (target_plan, (select auth.uid()), 'item_' || lower(tg_op),
          to_jsonb(coalesce(new, old)));
  return coalesce(new, old);
end;
$$;
create trigger exercise_plan_items_guard
  before insert or update or delete on public.exercise_plan_items
  for each row execute function public.exercise_plan_items_guard();

-- Sessions must match the approved item they were played against.
create function public.game_sessions_guard()
returns trigger language plpgsql security definer set search_path = ''
as $$
declare item record;
begin
  select i.exercise_key, i.assistance_mode into item
    from public.exercise_plan_items i where i.id = new.plan_item_id;
  if item.exercise_key is distinct from new.exercise_key
     or item.assistance_mode is distinct from new.assistance_mode then
    raise exception 'session does not match the approved exercise' using errcode = '23514';
  end if;
  return new;
end;
$$;
create trigger game_sessions_guard before insert on public.game_sessions
  for each row execute function public.game_sessions_guard();

-- A stored message creates a notification for the recipient.
create function public.messages_after()
returns trigger language plpgsql security definer set search_path = ''
as $$
begin
  insert into public.notifications (recipient_id, patient_id, type, related_table, related_id)
  values (new.recipient_id, new.patient_id, 'message', 'messages', new.id);
  return null;
end;
$$;
create trigger messages_after after insert on public.messages
  for each row execute function public.messages_after();

-- ===================================================================== grants
-- Start from nothing. anon gets no access at all.

revoke all on all tables in schema public from anon, authenticated;
revoke all on all functions in schema public from public, anon, authenticated;
revoke all on all sequences in schema public from anon, authenticated;

grant usage on schema public to authenticated;

grant execute on function
  public.is_physio(), public.is_own_patient(uuid), public.is_assigned_physio(uuid),
  public.can_access_patient(uuid), public.can_view_profile(uuid),
  public.plan_patient(uuid), public.plan_status(uuid), public.plan_proposed_by(uuid),
  public.patient_user(uuid), public.item_is_playable(uuid, uuid),
  public.exercise_level_for_grade(smallint)
  to authenticated;

grant select on public.profiles to authenticated;
grant update (full_name) on public.profiles to authenticated;

grant select, insert on public.patients to authenticated;
grant update (full_name, affected_side, bicep_circumference_cm, forearm_circumference_cm,
              arm_length_cm, clinical_notes) on public.patients to authenticated;

grant select on public.physio_patient_assignments to authenticated;

grant select, insert on public.mmt_assessments to authenticated;
grant update (clinical_grade, clinical_modifier, status, clinician_notes, exercise_level)
  on public.mmt_assessments to authenticated;

grant select, insert on public.movement_measurements to authenticated;

grant select, insert on public.exercise_plans to authenticated;
grant update (status, decision_notes, valid_from, valid_until)
  on public.exercise_plans to authenticated;

grant select, insert, update, delete on public.exercise_plan_items to authenticated;
grant select on public.exercise_plan_audit to authenticated;

grant select, insert on public.game_sessions to authenticated;

grant select, insert on public.messages to authenticated;
grant update (read_at) on public.messages to authenticated;

grant select, insert on public.notifications to authenticated;
grant update (read_at) on public.notifications to authenticated;

-- ============================================================== row level security

alter table public.profiles                    enable row level security;
alter table public.patients                    enable row level security;
alter table public.physio_patient_assignments  enable row level security;
alter table public.mmt_assessments             enable row level security;
alter table public.movement_measurements       enable row level security;
alter table public.exercise_plans              enable row level security;
alter table public.exercise_plan_items         enable row level security;
alter table public.exercise_plan_audit         enable row level security;
alter table public.game_sessions               enable row level security;
alter table public.messages                    enable row level security;
alter table public.notifications               enable row level security;

-- profiles
create policy profiles_select on public.profiles for select to authenticated
  using (public.can_view_profile(id));
create policy profiles_update_self on public.profiles for update to authenticated
  using (id = (select auth.uid())) with check (id = (select auth.uid()));

-- patients
create policy patients_select on public.patients for select to authenticated
  using (user_id = (select auth.uid()) or public.is_assigned_physio(id));
create policy patients_insert on public.patients for insert to authenticated
  with check (
    created_by = (select auth.uid())
    and ((public.is_physio() and user_id is null)
         or (not public.is_physio() and user_id = (select auth.uid()))));
create policy patients_update on public.patients for update to authenticated
  using (user_id = (select auth.uid()) or public.is_assigned_physio(id))
  with check (user_id = (select auth.uid()) or public.is_assigned_physio(id));

-- assignments: read only; written by an admin
create policy assignments_select on public.physio_patient_assignments for select to authenticated
  using (physio_id = (select auth.uid()) or public.is_own_patient(patient_id));

-- mmt_assessments
create policy mmt_select on public.mmt_assessments for select to authenticated
  using (public.can_access_patient(patient_id));
create policy mmt_insert on public.mmt_assessments for insert to authenticated
  with check (
    recorded_by = (select auth.uid())
    and (
      (public.is_own_patient(patient_id) and status = 'provisional')
      or (public.is_assigned_physio(patient_id)
          and (status = 'provisional' or confirmed_by = (select auth.uid())))));
create policy mmt_update on public.mmt_assessments for update to authenticated
  using (public.is_assigned_physio(patient_id))
  with check (public.is_assigned_physio(patient_id));

-- movement_measurements: append only
create policy measurements_select on public.movement_measurements for select to authenticated
  using (public.can_access_patient(patient_id));
create policy measurements_insert on public.movement_measurements for insert to authenticated
  with check (public.is_own_patient(patient_id));

-- exercise_plans
create policy plans_select on public.exercise_plans for select to authenticated
  using (public.can_access_patient(patient_id));
create policy plans_insert on public.exercise_plans for insert to authenticated
  with check (
    proposed_by = (select auth.uid())
    and (public.is_own_patient(patient_id) or public.is_assigned_physio(patient_id)));
create policy plans_decide on public.exercise_plans for update to authenticated
  using (public.is_assigned_physio(patient_id))
  with check (public.is_assigned_physio(patient_id));

-- exercise_plan_items
create policy items_select on public.exercise_plan_items for select to authenticated
  using (public.can_access_patient(public.plan_patient(plan_id)));
create policy items_insert on public.exercise_plan_items for insert to authenticated
  with check (
    public.plan_status(plan_id) = 'pending'
    and (public.is_assigned_physio(public.plan_patient(plan_id))
         or (public.is_own_patient(public.plan_patient(plan_id))
             and public.plan_proposed_by(plan_id) = (select auth.uid()))));
create policy items_update on public.exercise_plan_items for update to authenticated
  using (public.is_assigned_physio(public.plan_patient(plan_id)))
  with check (public.is_assigned_physio(public.plan_patient(plan_id)));
create policy items_delete on public.exercise_plan_items for delete to authenticated
  using (public.is_assigned_physio(public.plan_patient(plan_id)));

-- audit: read only
create policy audit_select on public.exercise_plan_audit for select to authenticated
  using (public.can_access_patient(public.plan_patient(plan_id)));

-- game_sessions: only against an approved, valid plan item
create policy sessions_select on public.game_sessions for select to authenticated
  using (public.can_access_patient(patient_id));
create policy sessions_insert on public.game_sessions for insert to authenticated
  with check (
    public.is_own_patient(patient_id)
    and public.item_is_playable(plan_item_id, patient_id));

-- messages: between a patient and one of their assigned physiotherapists
create policy messages_select on public.messages for select to authenticated
  using (sender_id = (select auth.uid()) or recipient_id = (select auth.uid()));
create policy messages_insert on public.messages for insert to authenticated
  with check (
    sender_id = (select auth.uid())
    and (
      (public.is_assigned_physio(patient_id)
       and recipient_id = public.patient_user(patient_id))
      or (public.is_own_patient(patient_id)
          and exists (select 1 from public.physio_patient_assignments a
                      where a.patient_id = messages.patient_id
                        and a.physio_id = messages.recipient_id and a.active))));
create policy messages_mark_read on public.messages for update to authenticated
  using (recipient_id = (select auth.uid()))
  with check (recipient_id = (select auth.uid()));

-- notifications: reminders by the assigned physio; the rest come from triggers
create policy notifications_select on public.notifications for select to authenticated
  using (recipient_id = (select auth.uid()));
create policy notifications_insert_reminder on public.notifications for insert to authenticated
  with check (
    type = 'reminder'
    and patient_id is not null
    and public.is_assigned_physio(patient_id)
    and recipient_id = public.patient_user(patient_id));
create policy notifications_mark_read on public.notifications for update to authenticated
  using (recipient_id = (select auth.uid()))
  with check (recipient_id = (select auth.uid()));
