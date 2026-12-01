-- pgTAP tests for the patient invitation migration (synthetic users and data only).
-- Run with `supabase test db` against a LOCAL stack (`supabase start`) after both
-- migrations are applied there. NOT RUN YET: no Supabase CLI or database is
-- available in the development environment.

begin;
select no_plan();

-- Synthetic accounts: physios one and two, patient accounts c, d, e, f, and a
-- physiotherapist-created patient record without a login.
insert into auth.users (id, email) values
  ('00000000-0000-0000-0000-0000000000b1', 'physio.one@example.test'),
  ('00000000-0000-0000-0000-0000000000b2', 'physio.two@example.test'),
  ('00000000-0000-0000-0000-0000000000c1', 'patient.c@example.test'),
  ('00000000-0000-0000-0000-0000000000c2', 'patient.d@example.test'),
  ('00000000-0000-0000-0000-0000000000c3', 'patient.e@example.test'),
  ('00000000-0000-0000-0000-0000000000c4', 'patient.f@example.test'),
  ('00000000-0000-0000-0000-0000000000c5', 'patient.g@example.test'),
  ('00000000-0000-0000-0000-0000000000c6', 'patient.h@example.test'),
  ('00000000-0000-0000-0000-0000000000c7', 'patient.i@example.test');
update public.profiles set role = 'physiotherapist'
 where id in ('00000000-0000-0000-0000-0000000000b1', '00000000-0000-0000-0000-0000000000b2');
insert into public.patients (id, patient_code, full_name, created_by) values
  ('10000000-0000-0000-0000-0000000000c1', 'PT-N1', 'New One', '00000000-0000-0000-0000-0000000000b1'),
  ('10000000-0000-0000-0000-0000000000c2', 'PT-N2', 'New Two', '00000000-0000-0000-0000-0000000000b1'),
  ('10000000-0000-0000-0000-0000000000c3', 'PT-N3', 'New Three', '00000000-0000-0000-0000-0000000000b1'),
  ('10000000-0000-0000-0000-0000000000c4', 'PT-N4', 'New Four', '00000000-0000-0000-0000-0000000000b1'),
  ('10000000-0000-0000-0000-0000000000c5', 'PT-N5', 'New Five', '00000000-0000-0000-0000-0000000000b1'),
  ('10000000-0000-0000-0000-0000000000c6', 'PT-N6', 'New Six', '00000000-0000-0000-0000-0000000000b1');
-- The creation trigger assigns the creating physiotherapist only when that
-- physiotherapist inserts as themselves, so assign explicitly here (admin step).
insert into public.physio_patient_assignments (physio_id, patient_id) values
  ('00000000-0000-0000-0000-0000000000b1', '10000000-0000-0000-0000-0000000000c1'),
  ('00000000-0000-0000-0000-0000000000b1', '10000000-0000-0000-0000-0000000000c2'),
  ('00000000-0000-0000-0000-0000000000b1', '10000000-0000-0000-0000-0000000000c3'),
  ('00000000-0000-0000-0000-0000000000b1', '10000000-0000-0000-0000-0000000000c4'),
  ('00000000-0000-0000-0000-0000000000b1', '10000000-0000-0000-0000-0000000000c5'),
  ('00000000-0000-0000-0000-0000000000b1', '10000000-0000-0000-0000-0000000000c6');

create temp table tok (name text primary key, token text);
grant all on tok to authenticated;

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

-- ------------------------------------------------------------ who may create
select set_config('role', 'anon', true);
select throws_ok(
  $$select public.create_patient_invite('10000000-0000-0000-0000-0000000000c1')$$,
  '42501', null, 'anonymous users cannot call create_patient_invite');
select pg_temp.act_as_admin();

select pg_temp.act_as('00000000-0000-0000-0000-0000000000c1');
select throws_ok(
  $$select public.create_patient_invite('10000000-0000-0000-0000-0000000000c1')$$,
  '42501', null, 'a patient cannot create an invitation');
select pg_temp.act_as('00000000-0000-0000-0000-0000000000b2');
select throws_ok(
  $$select public.create_patient_invite('10000000-0000-0000-0000-0000000000c1')$$,
  '42501', null, 'an unassigned physiotherapist cannot create an invitation');

-- ------------------------------------------------------- creation and storage
select pg_temp.act_as('00000000-0000-0000-0000-0000000000b1');
select lives_ok($$
  insert into tok select 'n1', (public.create_patient_invite(
    '10000000-0000-0000-0000-0000000000c1')->>'token')$$,
  'the assigned physiotherapist creates an invitation');
select is((select length(replace(token, '-', '')) from tok where name = 'n1'), 24,
  'the token has 24 characters (96 bits)');
select throws_ok($$select token_hash from public.patient_invites$$, '42501', null,
  'the token hash cannot be read through the API');
select is((select count(*)::int from public.patient_invites), 1,
  'the assigned physiotherapist sees the invitation row');
select pg_temp.act_as_admin();
select is(
  (select token_hash from public.patient_invites
    where patient_id = '10000000-0000-0000-0000-0000000000c1'),
  encode(sha256(convert_to(replace((select token from tok where name = 'n1'), '-', ''), 'UTF8')), 'hex'),
  'only the SHA-256 hash of the token is stored');
select ok((select expires_at between now() + interval '6 days 23 hours'
                                  and now() + interval '7 days 1 hour'
             from public.patient_invites
            where patient_id = '10000000-0000-0000-0000-0000000000c1'),
  'the invitation expires after 7 days');

select pg_temp.act_as('00000000-0000-0000-0000-0000000000c1');
select is((select count(*)::int from public.patient_invites), 0,
  'a patient sees no invitations');

-- ------------------------------------------------------------------ claiming
select pg_temp.act_as('00000000-0000-0000-0000-0000000000c1');
select is(public.claim_patient_invite('NOT-A-CODE')->>'status', 'invalid', 'a wrong code is invalid');
select is(public.claim_patient_invite('0000-0000-0000-0000-0000-0000')->>'status', 'invalid',
  'a well-formed but unknown code is invalid');
select is(public.claim_patient_invite('1111-1111-1111-1111-1111-1111')->>'status', 'invalid', 'attempt 3');
select is(public.claim_patient_invite('2222-2222-2222-2222-2222-2222')->>'status', 'invalid', 'attempt 4');
select is(public.claim_patient_invite('3333-3333-3333-3333-3333-3333')->>'status', 'invalid', 'attempt 5');
select is(
  public.claim_patient_invite((select token from tok where name = 'n1'))->>'status', 'locked',
  'after 5 failures the account is locked, even with the right code');

select pg_temp.act_as('00000000-0000-0000-0000-0000000000c2');
select is(
  public.claim_patient_invite(lower((select token from tok where name = 'n1')))->>'status', 'ok',
  'another account claims the invitation (lower case and spacing are tolerated)');
select pg_temp.act_as_admin();
select is(
  (select user_id from public.patients where id = '10000000-0000-0000-0000-0000000000c1'),
  '00000000-0000-0000-0000-0000000000c2'::uuid, 'the account is linked to the record');
select is((select status from public.patient_invites
            where patient_id = '10000000-0000-0000-0000-0000000000c1'), 'claimed',
  'the invitation is used up');

select pg_temp.act_as('00000000-0000-0000-0000-0000000000c3');
select is(
  public.claim_patient_invite((select token from tok where name = 'n1'))->>'status', 'invalid',
  'a used invitation cannot be claimed again');

-- A linked patient cannot get a new invitation, and an account cannot claim twice.
select pg_temp.act_as('00000000-0000-0000-0000-0000000000b1');
select throws_ok(
  $$select public.create_patient_invite('10000000-0000-0000-0000-0000000000c1')$$,
  '23514', null, 'a patient who already has a login gets no new invitation');
select lives_ok($$
  insert into tok select 'n2', (public.create_patient_invite(
    '10000000-0000-0000-0000-0000000000c2')->>'token')$$, 'invitation for the second record');
select pg_temp.act_as('00000000-0000-0000-0000-0000000000c2');
select is(
  public.claim_patient_invite((select token from tok where name = 'n2'))->>'status',
  'already_linked', 'one account cannot claim a second patient record');

-- A physiotherapist account cannot claim.
select pg_temp.act_as('00000000-0000-0000-0000-0000000000b1');
select is(
  public.claim_patient_invite((select token from tok where name = 'n2'))->>'status',
  'not_allowed', 'a physiotherapist account cannot claim');

-- ------------------------------------------------------ revoking and replacing
select is(public.revoke_patient_invite('10000000-0000-0000-0000-0000000000c2'), 1,
  'the assigned physiotherapist revokes the invitation');
select pg_temp.act_as('00000000-0000-0000-0000-0000000000c3');
select is(
  public.claim_patient_invite((select token from tok where name = 'n2'))->>'status',
  'invalid', 'a revoked invitation cannot be claimed');
select pg_temp.act_as('00000000-0000-0000-0000-0000000000b2');
select throws_ok(
  $$select public.revoke_patient_invite('10000000-0000-0000-0000-0000000000c2')$$,
  '42501', null, 'an unassigned physiotherapist cannot revoke');

select pg_temp.act_as('00000000-0000-0000-0000-0000000000b1');
select lives_ok($$
  insert into tok select 'n3a', (public.create_patient_invite(
    '10000000-0000-0000-0000-0000000000c3')->>'token')$$, 'first invitation for record three');
select lives_ok($$
  insert into tok select 'n3b', (public.create_patient_invite(
    '10000000-0000-0000-0000-0000000000c3')->>'token')$$, 'a second one replaces it');
select pg_temp.act_as('00000000-0000-0000-0000-0000000000c3');
select is(
  public.claim_patient_invite((select token from tok where name = 'n3a'))->>'status',
  'invalid', 'the replaced invitation is dead');

-- ------------------------------------------------------------------- expiry
select pg_temp.act_as_admin();
update public.patient_invites
   set created_at = now() - interval '8 days', expires_at = now() - interval '1 day'
 where patient_id = '10000000-0000-0000-0000-0000000000c3' and status = 'active';
select pg_temp.act_as('00000000-0000-0000-0000-0000000000c4');
select is(
  public.claim_patient_invite((select token from tok where name = 'n3b'))->>'status',
  'invalid', 'an expired invitation cannot be claimed');

-- --------------------------------------------------------------------- audit
select pg_temp.act_as('00000000-0000-0000-0000-0000000000b1');
select ok(
  (select array_agg(action order by id) @> array['created', 'claimed']
     from public.patient_invite_audit
    where patient_id = '10000000-0000-0000-0000-0000000000c1'),
  'creation and claim are in the audit log');
select pg_temp.act_as('00000000-0000-0000-0000-0000000000b2');
select is((select count(*)::int from public.patient_invite_audit), 0,
  'an unassigned physiotherapist sees no audit rows');
select pg_temp.act_as('00000000-0000-0000-0000-0000000000c2');
select throws_ok($$insert into public.patient_invite_audit (patient_id, action)
  values ('10000000-0000-0000-0000-0000000000c1', 'claimed')$$, '42501', null,
  'the audit log cannot be written through the API');
select throws_ok($$select * from public.patient_invite_attempts$$, '42501', null,
  'the attempt log is not readable through the API');

-- -------------------------------------------- patients no longer self-register
select pg_temp.act_as('00000000-0000-0000-0000-0000000000c4');
select throws_ok($$insert into public.patients (patient_code, full_name, created_by, user_id)
  values ('SELF-1', 'Self Registered', '00000000-0000-0000-0000-0000000000c4',
          '00000000-0000-0000-0000-0000000000c4')$$, '42501', null,
  'a patient cannot create their own unassigned patient record');
select pg_temp.act_as('00000000-0000-0000-0000-0000000000b1');
select lives_ok($$insert into public.patients (patient_code, full_name, created_by)
  values ('PT-OK', 'Made By Physio', '00000000-0000-0000-0000-0000000000b1')$$,
  'a physiotherapist can still register a patient');
select throws_ok($$insert into public.patients (patient_code, full_name, created_by)
  values ('PT-FORGED', 'Forged Creator', '00000000-0000-0000-0000-0000000000b2')$$,
  '42501', null, 'the creator cannot be spoofed');

-- ======================================================= regression tests (review)

-- Structure: nothing but the physiotherapist's own view is reachable by the API.
select function_privs_are('public', 'claim_patient_invite', array['text'], 'anon',
  array[]::text[], 'anon cannot execute claim_patient_invite');
select function_privs_are('public', 'create_patient_invite', array['uuid'], 'anon',
  array[]::text[], 'anon cannot execute create_patient_invite');
select function_privs_are('public', 'revoke_patient_invite', array['uuid'], 'anon',
  array[]::text[], 'anon cannot execute revoke_patient_invite');
select function_privs_are('public', 'claim_patient_invite', array['text'], 'authenticated',
  array['EXECUTE'], 'signed-in users can execute claim_patient_invite');
select table_privs_are('public', 'patient_invite_attempts', 'authenticated',
  array[]::text[], 'the attempt log has no API privileges');
select table_privs_are('public', 'patient_invite_attempts', 'anon',
  array[]::text[], 'nor for anon');
select table_privs_are('public', 'patient_invites', 'authenticated', array[]::text[],
  'the invitation table has no whole-table privilege (only listed columns)');
select column_privs_are('public', 'patient_invites', 'token_hash', 'authenticated',
  array[]::text[], 'nobody can read the token hash column');
select is(
  (select count(*)::int from pg_catalog.pg_proc p
    join pg_catalog.pg_namespace n on n.oid = p.pronamespace
   where n.nspname = 'public'
     and p.proname in ('create_patient_invite', 'revoke_patient_invite', 'claim_patient_invite')
     and p.prosecdef and p.proconfig @> array['search_path=""']),
  3, 'all three SECURITY DEFINER functions pin an empty search_path');
select col_is_unique('public', 'patients', 'user_id',
  'one login can be linked to one record (the backstop for simultaneous claims)');
select col_is_unique('public', 'patient_invites', 'token_hash', 'token hashes are unique');
select policy_cmd_is('public', 'patients', 'patients_insert', 'INSERT',
  'the patients insert policy exists and is for INSERT');

-- Invitations for records four to six.
select pg_temp.act_as('00000000-0000-0000-0000-0000000000b1');
select lives_ok($$
  insert into tok select 'n4', (public.create_patient_invite(
    '10000000-0000-0000-0000-0000000000c4')->>'token')$$, 'invitation for record four');
select lives_ok($$
  insert into tok select 'n5', (public.create_patient_invite(
    '10000000-0000-0000-0000-0000000000c5')->>'token')$$, 'invitation for record five');
select lives_ok($$
  insert into tok select 'n6', (public.create_patient_invite(
    '10000000-0000-0000-0000-0000000000c6')->>'token')$$, 'invitation for record six');

-- A persistent guesser is held back for a day, not just 15 minutes: twenty
-- failures hours ago still lock the account.
select pg_temp.act_as_admin();
insert into public.patient_invite_attempts (user_id, attempted_at, succeeded)
select '00000000-0000-0000-0000-0000000000c5', now() - interval '3 hours', false
  from generate_series(1, 20);
select pg_temp.act_as('00000000-0000-0000-0000-0000000000c5');
select is(
  public.claim_patient_invite((select token from tok where name = 'n4'))->>'status', 'locked',
  '20 failures within 24 hours lock an account even after the 15 minute window');

-- Failures older than 24 hours do not lock, and there is NO global lock: many
-- recent failures by other accounts never stop a legitimate claim.
select pg_temp.act_as_admin();
insert into public.patient_invite_attempts (user_id, attempted_at, succeeded)
select '00000000-0000-0000-0000-0000000000c6', now() - interval '25 hours', false
  from generate_series(1, 50);
insert into public.patient_invite_attempts (user_id, attempted_at, succeeded)
select u, now() - interval '1 minute', false
  from unnest(array['00000000-0000-0000-0000-0000000000c1',
                    '00000000-0000-0000-0000-0000000000c3',
                    '00000000-0000-0000-0000-0000000000c4']::uuid[]) u,
       generate_series(1, 100);
select pg_temp.act_as('00000000-0000-0000-0000-0000000000c6');
select is(
  public.claim_patient_invite((select token from tok where name = 'n5'))->>'status', 'ok',
  'old failures and other accounts failures never block a valid claim');

-- A record nobody looks after cannot be claimed.
select pg_temp.act_as_admin();
update public.physio_patient_assignments set active = false
 where patient_id = '10000000-0000-0000-0000-0000000000c6';
select pg_temp.act_as('00000000-0000-0000-0000-0000000000c7');
select is(
  public.claim_patient_invite((select token from tok where name = 'n6'))->>'status', 'invalid',
  'a record with no active physiotherapist cannot be claimed');

-- A used code stays dead for a second account.
select is(
  public.claim_patient_invite((select token from tok where name = 'n5'))->>'status', 'invalid',
  'a claimed code cannot be claimed again by a second account');

-- Registered records are all still present (nothing here deletes data).
select pg_temp.act_as_admin();
select is((select count(*)::int from public.patients
            where patient_code in ('PT-N1', 'PT-N2', 'PT-N3', 'PT-N4', 'PT-N5', 'PT-N6')),
  6, 'registered patient records are all still present');

select * from finish();
rollback;
