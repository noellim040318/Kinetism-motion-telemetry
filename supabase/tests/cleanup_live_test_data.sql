-- Clean up synthetic data left in Kinetism-Dev by the live tests.
--
-- NOT RUN. NEVER RUNS AUTOMATICALLY. Paste into the Supabase SQL editor of the
-- Kinetism-Dev project and press Run, yourself.
--
-- It is a DRY RUN by default: the whole script runs in one transaction that ends
-- with ROLLBACK, and it only deletes when ALL THREE of these are changed by you:
--   1. apply        = true
--   2. confirm_text = 'DELETE SYNTHETIC TEST DATA'
--   3. the last line "rollback;" is replaced by "commit;"
--
-- What counts as synthetic test data. A row is targeted only if EVERY condition
-- for its kind holds, never because of a name or a code prefix alone:
--   * patient records: no login (user_id is null), created by one of the two test
--     physiotherapists, full_name exactly 'Live Test Patient', patient_code exactly
--     LIVE- plus the 13-digit millisecond timestamp the tests use, AND nobody
--     other than the two test physiotherapists is assigned to it.
--   * messages, assessments, measurements, game sessions: client_id exactly
--     live-<13 digits>-<tag>, AND written by or between the four test accounts,
--     AND attached to one of the four test patient records or a targeted one.
--   * plans: proposed by a test account, for a test patient record, with one of
--     the exact rationale texts the live tests write.
--   * notifications: addressed to a test account AND pointing at a targeted
--     message or plan.
-- The two permanent test patient records themselves (linked to Patient A and
-- Patient B) and the four accounts are NEVER deleted.
--
-- Safety checks that abort the script (no deletion, even with apply = true):
--   * fewer or more than the four expected test accounts are found;
--   * a targeted patient record has any row that is NOT itself targeted (deleting
--     a record cascades to everything under it);
--   * more than max_patients records are targeted.
--
-- Read the result table at the bottom BEFORE changing anything.

begin;

create temp table _params as select
  false::boolean as apply,                                  -- 1. set true to delete
  ''::text       as confirm_text,                           -- 2. 'DELETE SYNTHETIC TEST DATA'
  -- EDIT: the exact emails of the four synthetic accounts.
  'patient1@example.test'::text as patient_a_email,
  'patient2@example.test'::text as patient_b_email,
  'physio1@example.test'::text as physio_one_email,
  'physio2@example.test'::text as physio_two_email,
  25::int        as max_patients;

create temp table _accounts as
select u.id, u.email,
       case u.email
         when p.patient_a_email  then 'patient_a'
         when p.patient_b_email  then 'patient_b'
         when p.physio_one_email then 'physio_one'
         when p.physio_two_email then 'physio_two'
       end as role_name
  from auth.users u, _params p
 where u.email in (p.patient_a_email, p.patient_b_email, p.physio_one_email, p.physio_two_email);

-- Throwaway logins made by the invitation live test: kin-live-<13 digits>@example.test
-- (or ...-b@...). Exact pattern, patient role, and never one of the four accounts.
create temp table _t_auth as
select u.id, u.email
  from auth.users u
  join public.profiles pr on pr.id = u.id and pr.role = 'patient'
 where u.email ~ '^kin-live-[0-9]{13}(-b)?@example\.test$'
   and u.id not in (select id from _accounts);

-- The permanent test patient records (never deleted).
create temp table _base_patients as
select pt.id from public.patients pt
 where pt.user_id in (select id from _accounts where role_name like 'patient%');

-- Patient records created by the live tests.
create temp table _t_patients as
select pt.id, pt.patient_code, pt.created_at
  from public.patients pt
 where (pt.user_id is null or pt.user_id in (select id from _t_auth))
   and pt.created_by in (select id from _accounts where role_name like 'physio%')
   and pt.full_name = 'Live Test Patient'
   and pt.patient_code ~ '^LIVE-[0-9]{13}$'
   and not exists (select 1 from public.physio_patient_assignments a
                    where a.patient_id = pt.id
                      and a.physio_id not in (select id from _accounts where role_name like 'physio%'));

-- Invitations, their audit rows and the claim attempts of synthetic records and
-- throwaway logins. They go with the record or the login (cascade); listed so
-- you can see them.
create temp table _t_invites as
select i.id, i.patient_id, i.status from public.patient_invites i
 where i.patient_id in (select id from _t_patients);

create temp table _scope as
select id from _base_patients union select id from _t_patients;

create temp table _t_messages as
select m.id, m.patient_id, m.client_id
  from public.messages m
 where m.client_id ~ '^live-[0-9]{13}-[a-z0-9-]+$'
   and m.sender_id    in (select id from _accounts)
   and m.recipient_id in (select id from _accounts)
   and m.patient_id   in (select id from _scope);

create temp table _t_assessments as
select a.id, a.patient_id, a.client_id from public.mmt_assessments a
 where a.client_id ~ '^live-[0-9]{13}-[a-z0-9-]+$'
   and a.recorded_by in (select id from _accounts)
   and a.patient_id  in (select id from _scope);

create temp table _t_measurements as
select m.id, m.patient_id, m.client_id from public.movement_measurements m
 where m.client_id ~ '^live-[0-9]{13}-[a-z0-9-]+$'
   and m.patient_id in (select id from _scope);

create temp table _t_plans as
select p.id, p.patient_id, p.rationale from public.exercise_plans p
 where p.proposed_by in (select id from _accounts)
   and p.patient_id  in (select id from _scope)
   and p.rationale ~ '^(live test [0-9]{13}|live proposal test|dashboard test|session sync test)$';

create temp table _t_sessions as
select s.id, s.patient_id, s.client_id from public.game_sessions s
 where s.client_id ~ '^live-[0-9]{13}-[a-z0-9-]+$'
   and s.patient_id in (select id from _scope);
-- Sessions that hang off a targeted plan item must go with that plan.
insert into _t_sessions
select s.id, s.patient_id, s.client_id
  from public.game_sessions s
  join public.exercise_plan_items i on i.id = s.plan_item_id
 where i.plan_id in (select id from _t_plans)
   and s.id not in (select id from _t_sessions);

create temp table _t_notifications as
select n.id from public.notifications n
 where n.recipient_id in (select id from _accounts)
   and ((n.related_table = 'messages'       and n.related_id in (select id from _t_messages))
     or (n.related_table = 'exercise_plans' and n.related_id in (select id from _t_plans)));

-- What deleting a targeted patient record would also take with it that is NOT
-- itself targeted. Must be empty for the script to be allowed to delete.
create temp table _blast as
select 'message' as kind, m.id::text as row_id, m.patient_id from public.messages m
 where m.patient_id in (select id from _t_patients) and m.id not in (select id from _t_messages)
union all
select 'assessment', a.id::text, a.patient_id from public.mmt_assessments a
 where a.patient_id in (select id from _t_patients) and a.id not in (select id from _t_assessments)
union all
select 'measurement', m.id::text, m.patient_id from public.movement_measurements m
 where m.patient_id in (select id from _t_patients) and m.id not in (select id from _t_measurements)
union all
select 'plan', p.id::text, p.patient_id from public.exercise_plans p
 where p.patient_id in (select id from _t_patients) and p.id not in (select id from _t_plans)
union all
select 'session', s.id::text, s.patient_id from public.game_sessions s
 where s.patient_id in (select id from _t_patients) and s.id not in (select id from _t_sessions)
union all
select 'notification', n.id::text, n.patient_id from public.notifications n
 where n.patient_id in (select id from _t_patients) and n.id not in (select id from _t_notifications)
union all
-- Deleting a throwaway login also deletes everything it sent or received.
select 'message of a throwaway login', m.id::text, m.patient_id from public.messages m
 where (m.sender_id in (select id from _t_auth) or m.recipient_id in (select id from _t_auth))
   and m.id not in (select id from _t_messages)
union all
-- A throwaway login linked to a record that is not targeted.
select 'throwaway login linked to a non-synthetic record', pt.id::text, pt.id from public.patients pt
 where pt.user_id in (select id from _t_auth) and pt.id not in (select id from _t_patients);

-- The report: exactly what is targeted. Captured BEFORE any deletion.
create temp table _report as
select 1 as ord, 'ACCOUNTS FOUND (need 4)' as kind,
       count(*)::text as detail, null::text as row_id
  from _accounts
union all select 2, 'patient records targeted', count(*)::text, null from _t_patients
union all select 3, 'messages targeted', count(*)::text, null from _t_messages
union all select 4, 'assessments targeted', count(*)::text, null from _t_assessments
union all select 5, 'measurements targeted', count(*)::text, null from _t_measurements
union all select 6, 'plans targeted (items and audit go with them)', count(*)::text, null from _t_plans
union all select 7, 'game sessions targeted', count(*)::text, null from _t_sessions
union all select 8, 'notifications targeted', count(*)::text, null from _t_notifications
union all select 8, 'invitations targeted (with their audit rows)', count(*)::text, null from _t_invites
union all select 8, 'throwaway test logins targeted (kin-live-...@example.test)', count(*)::text, null from _t_auth
union all select 9, 'BLOCKERS: rows under targeted patients that are not targeted (must be 0)',
       count(*)::text, null from _blast
union all select 20, 'patient record', patient_code, id::text from _t_patients
union all select 21, 'message', client_id, id::text from _t_messages
union all select 22, 'assessment', client_id, id::text from _t_assessments
union all select 23, 'measurement', client_id, id::text from _t_measurements
union all select 24, 'plan', rationale, id::text from _t_plans
union all select 25, 'game session', client_id, id::text from _t_sessions
union all select 26, 'notification', null, id::text from _t_notifications
union all select 27, 'invitation', status, id::text from _t_invites
union all select 28, 'throwaway login', email, id::text from _t_auth
union all select 30, 'BLOCKER ' || kind, patient_id::text, row_id from _blast;

-- The deletion. Does nothing unless apply = true AND the confirmation text matches.
do $cleanup$
declare
  v_apply   boolean;
  v_confirm text;
  v_max     int;
  n         int;
begin
  select apply, confirm_text, max_patients into v_apply, v_confirm, v_max from _params;
  if not v_apply then
    raise notice 'DRY RUN: apply is false, nothing was deleted.';
    return;
  end if;
  if v_confirm is distinct from 'DELETE SYNTHETIC TEST DATA' then
    raise exception 'apply is true but confirm_text does not match: nothing deleted';
  end if;
  if (select count(*) from _accounts) <> 4 then
    raise exception 'expected exactly 4 test accounts, found %: nothing deleted',
      (select count(*) from _accounts);
  end if;
  if (select count(distinct role_name) from _accounts) <> 4 then
    raise exception 'the four account emails are not distinct roles: nothing deleted';
  end if;
  if (select count(*) from _t_patients) > v_max then
    raise exception 'more than % patient records targeted: nothing deleted', v_max;
  end if;
  if (select count(*) from _blast) > 0 then
    raise exception 'a targeted patient record has rows that are not synthetic test data: nothing deleted';
  end if;

  delete from public.game_sessions         where id in (select id from _t_sessions);
  get diagnostics n = row_count;  raise notice 'deleted % game sessions', n;
  delete from public.movement_measurements where id in (select id from _t_measurements);
  get diagnostics n = row_count;  raise notice 'deleted % measurements', n;
  delete from public.mmt_assessments       where id in (select id from _t_assessments);
  get diagnostics n = row_count;  raise notice 'deleted % assessments', n;
  delete from public.notifications         where id in (select id from _t_notifications);
  get diagnostics n = row_count;  raise notice 'deleted % notifications', n;
  delete from public.messages              where id in (select id from _t_messages);
  get diagnostics n = row_count;  raise notice 'deleted % messages', n;
  delete from public.exercise_plans        where id in (select id from _t_plans);
  get diagnostics n = row_count;  raise notice 'deleted % plans', n;
  delete from public.patients              where id in (select id from _t_patients);
  get diagnostics n = row_count;  raise notice 'deleted % patient records (invitations and audit rows with them)', n;
  -- Throwaway logins last: their profile, attempts and audit actor links go with them.
  -- A foreign key from a row that is not cleaned up (for example a plan they
  -- proposed) makes this fail, which aborts everything.
  delete from auth.users                   where id in (select id from _t_auth);
  get diagnostics n = row_count;  raise notice 'deleted % throwaway logins', n;
end
$cleanup$;

-- Read this result. With apply = false it shows what WOULD be deleted.
select kind, detail, row_id from _report order by ord, row_id;

rollback;   -- DRY RUN. Replace this line with "commit;" only after you approve the list above.
