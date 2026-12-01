-- pgTAP access tests for the Kinetism schema (synthetic users and data only).
-- Run with `supabase test db` against a LOCAL stack (`supabase start`), never
-- against a project holding real patients. NOT RUN YET: no Supabase CLI or
-- database is available in the development environment.

begin;
select plan(26);

-- Synthetic accounts: two patients, two physiotherapists.
insert into auth.users (id, email) values
  ('00000000-0000-0000-0000-0000000000a1', 'patient.a@example.test'),
  ('00000000-0000-0000-0000-0000000000a2', 'patient.b@example.test'),
  ('00000000-0000-0000-0000-0000000000b1', 'physio.one@example.test'),
  ('00000000-0000-0000-0000-0000000000b2', 'physio.two@example.test');

-- Admin step (postgres): promote physios, create patients, link, assign.
update public.profiles set role = 'physiotherapist'
 where id in ('00000000-0000-0000-0000-0000000000b1', '00000000-0000-0000-0000-0000000000b2');
insert into public.patients (id, user_id, patient_code, full_name, affected_side) values
  ('10000000-0000-0000-0000-0000000000a1', '00000000-0000-0000-0000-0000000000a1', 'PT-A', 'Patient A', 'right'),
  ('10000000-0000-0000-0000-0000000000a2', '00000000-0000-0000-0000-0000000000a2', 'PT-B', 'Patient B', 'left');
insert into public.physio_patient_assignments (physio_id, patient_id) values
  ('00000000-0000-0000-0000-0000000000b1', '10000000-0000-0000-0000-0000000000a1'),
  ('00000000-0000-0000-0000-0000000000b2', '10000000-0000-0000-0000-0000000000a2');

create or replace function pg_temp.act_as(uid uuid) returns void language plpgsql as $$
begin
  perform set_config('request.jwt.claims',
    json_build_object('sub', uid, 'role', 'authenticated')::text, true);
  perform set_config('role', 'authenticated', true);
end $$;
create or replace function pg_temp.act_as_admin() returns void language plpgsql as $$
begin
  perform set_config('request.jwt.claims', '', true);
  perform set_config('role', 'postgres', true);
end $$;

-- ------------------------------------------------------------ anonymous access
select set_config('role', 'anon', true);
select throws_ok($$select * from public.patients$$, '42501', null, 'anon cannot read patients');
select pg_temp.act_as_admin();

-- --------------------------------------------------------- patient isolation
select pg_temp.act_as('00000000-0000-0000-0000-0000000000a1');
select is((select count(*)::int from public.patients), 1, 'patient A sees only their own row');
select is((select patient_code from public.patients), 'PT-A', 'and it is theirs');
select throws_ok(
  $$update public.profiles set role = 'physiotherapist' where id = '00000000-0000-0000-0000-0000000000a1'$$,
  '42501', null, 'a patient cannot give themselves the physiotherapist role');
select throws_ok(
  $$insert into public.physio_patient_assignments (physio_id, patient_id)
    values ('00000000-0000-0000-0000-0000000000b1', '10000000-0000-0000-0000-0000000000a1')$$,
  '42501', null, 'a patient cannot create assignments');

-- Provisional assessment saves; a confirmed one is refused; retry is idempotent.
select lives_ok($$insert into public.mmt_assessments
  (client_id, patient_id, side, movement, provisional_grade, grading_version)
  values ('a1-shoulder-1', '10000000-0000-0000-0000-0000000000a1', 'right',
          'shoulder_abduction', 2, 'rule-v1')$$, 'patient saves a provisional assessment');
select throws_ok($$insert into public.mmt_assessments
  (client_id, patient_id, side, movement, status, clinical_grade, confirmed_by)
  values ('a1-shoulder-2', '10000000-0000-0000-0000-0000000000a1', 'right',
          'shoulder_abduction', 'confirmed', 3, '00000000-0000-0000-0000-0000000000a1')$$,
  '42501', null, 'a patient cannot confirm their own grade');
select throws_ok($$insert into public.mmt_assessments
  (client_id, patient_id, side, movement, provisional_grade)
  values ('a1-shoulder-1', '10000000-0000-0000-0000-0000000000a1', 'right',
          'shoulder_abduction', 2)$$,
  '23505', null, 'a retried upload with the same client_id is rejected, not duplicated');
select throws_ok($$insert into public.mmt_assessments
  (client_id, patient_id, side, movement, provisional_grade)
  values ('b-forged', '10000000-0000-0000-0000-0000000000a2', 'left', 'elbow_flexion', 1)$$,
  '42501', null, 'a patient cannot write into another patient');

-- Patient proposes a plan: it is pending, and cannot be approved by the patient.
select lives_ok($$insert into public.exercise_plans (id, patient_id, rationale)
  values ('20000000-0000-0000-0000-0000000000a1', '10000000-0000-0000-0000-0000000000a1',
          'rule-based suggestion')$$, 'patient proposes a plan');
select lives_ok($$insert into public.exercise_plan_items
  (plan_id, exercise_key, exercise_level, assistance_mode, prescribed_reps, caregiver_required)
  values ('20000000-0000-0000-0000-0000000000a1', 'pnf_d1', 1, 'passive', 8, true)$$,
  'with an item');
select is((select status from public.exercise_plans), 'pending', 'the plan is pending');
select lives_ok($$update public.exercise_plans set status = 'approved'
  where id = '20000000-0000-0000-0000-0000000000a1'$$, 'the update runs but matches no visible row');
select pg_temp.act_as_admin();
select is((select status from public.exercise_plans), 'pending', 'a patient cannot approve a plan');
select pg_temp.act_as('00000000-0000-0000-0000-0000000000a1');
select throws_ok($$insert into public.game_sessions
  (client_id, patient_id, plan_item_id, game_name, exercise_key, assistance_mode)
  select 's1', '10000000-0000-0000-0000-0000000000a1', id, 'PNF D1', 'pnf_d1', 'passive'
  from public.exercise_plan_items$$,
  '42501', null, 'a pending plan cannot be played');

-- ------------------------------------------------- physiotherapist scoping
select pg_temp.act_as('00000000-0000-0000-0000-0000000000b2');
select is((select count(*)::int from public.exercise_plans), 0,
  'an unassigned physiotherapist sees no plans of patient A');
select lives_ok($$update public.exercise_plans set status = 'approved'
  where id = '20000000-0000-0000-0000-0000000000a1'$$, 'their update matches no visible row');
select pg_temp.act_as_admin();
select is((select status from public.exercise_plans), 'pending',
  'an unassigned physiotherapist cannot approve');

select pg_temp.act_as('00000000-0000-0000-0000-0000000000b1');
select lives_ok($$update public.exercise_plans set status = 'approved'
  where id = '20000000-0000-0000-0000-0000000000a1'$$, 'the assigned physiotherapist approves');
select is((select decided_by::text from public.exercise_plans),
  '00000000-0000-0000-0000-0000000000b1', 'approval records who decided');
select lives_ok($$update public.mmt_assessments
  set status = 'confirmed', clinical_grade = 3, clinical_modifier = 'plus'
  where client_id = 'a1-shoulder-1'$$, 'the assigned physiotherapist confirms a grade');
select is((select exercise_level::int from public.mmt_assessments where client_id = 'a1-shoulder-1'),
  3, 'exercise level is stored separately from the clinical grade');
select throws_ok($$insert into public.mmt_assessments
  (client_id, patient_id, side, movement, status, clinical_grade, clinical_modifier, confirmed_by)
  values ('a1-elbow-x', '10000000-0000-0000-0000-0000000000a1', 'right', 'elbow_flexion',
          'confirmed', 1, 'plus', '00000000-0000-0000-0000-0000000000b1')$$,
  '23514', null, 'a plus modifier is refused on grade 1');
select throws_ok($$insert into public.messages (client_id, patient_id, recipient_id, body)
  values ('m1', '10000000-0000-0000-0000-0000000000a2',
          '00000000-0000-0000-0000-0000000000a2', 'hello')$$,
  '42501', null, 'a physiotherapist cannot message an unassigned patient');

-- ------------------------------------------- approval now allows the session
select pg_temp.act_as('00000000-0000-0000-0000-0000000000a1');
select lives_ok($$insert into public.game_sessions
  (client_id, patient_id, plan_item_id, game_name, exercise_key, assistance_mode, reps)
  select 's1', '10000000-0000-0000-0000-0000000000a1', id, 'PNF D1', 'pnf_d1', 'passive', 8
  from public.exercise_plan_items$$, 'an approved plan can be played and saved');

select pg_temp.act_as('00000000-0000-0000-0000-0000000000a2');
select is((select count(*)::int from public.game_sessions), 0,
  'patient B cannot read patient A sessions');

select pg_temp.act_as_admin();
select * from finish();
rollback;
