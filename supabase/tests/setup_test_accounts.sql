-- Set up the four SYNTHETIC test accounts in Kinetism-Dev, by email.
--
-- Run this yourself in the Supabase SQL editor of the Kinetism-Dev project AFTER
-- you created the four logins in Authentication > Users (see TEST_ACCOUNTS.md).
-- It is safe to run more than once: every step skips what already exists.
-- It deletes nothing and touches only rows of the four emails below.
--
-- 1. EDIT the four emails in the first block so they match the logins you created.
-- 2. Press Run.
-- 3. Check that the result table at the bottom says "OK" in every row.

create temp table _emails as select
  'patient1@example.test'::text  as patient_a,
  'patient2@example.test'::text  as patient_b,
  'physio1@example.test'::text as physio_one,
  'physio2@example.test'::text as physio_two;

-- Physiotherapists. (A new login is always a patient; only an administrator,
-- which is you here, can change that.)
update public.profiles set role = 'physiotherapist'
 where id in (select id from auth.users
               where email in (select physio_one from _emails union select physio_two from _emails));

-- One patient record per patient login (synthetic names, no real data). A login
-- that already has a record keeps it: nothing is inserted, changed or deleted.
insert into public.patients (patient_code, full_name, affected_side, user_id)
select 'SYN-A', 'Synthetic Patient A', 'right', u.id
  from auth.users u, _emails e
 where u.email = e.patient_a
   and not exists (select 1 from public.patients p where p.user_id = u.id)
on conflict (patient_code) do nothing;
insert into public.patients (patient_code, full_name, affected_side, user_id)
select 'SYN-B', 'Synthetic Patient B', 'left', u.id
  from auth.users u, _emails e
 where u.email = e.patient_b
   and not exists (select 1 from public.patients p where p.user_id = u.id)
on conflict (patient_code) do nothing;

-- Physio One looks after Patient A; Physio Two looks after Patient B (whatever
-- record each patient login is linked to).
insert into public.physio_patient_assignments (physio_id, patient_id)
select ph.id, pt.id
  from _emails e
  join auth.users ph on ph.email = e.physio_one
  join auth.users pa on pa.email = e.patient_a
  join public.patients pt on pt.user_id = pa.id
on conflict (physio_id, patient_id) do update set active = true, ended_at = null;
insert into public.physio_patient_assignments (physio_id, patient_id)
select ph.id, pt.id
  from _emails e
  join auth.users ph on ph.email = e.physio_two
  join auth.users pb on pb.email = e.patient_b
  join public.patients pt on pt.user_id = pb.id
on conflict (physio_id, patient_id) do update set active = true, ended_at = null;

-- Check. Every row must say OK.
select check_name, case when ok then 'OK' else 'PROBLEM: see TEST_ACCOUNTS.md' end as result
from (
  select 'login exists: ' || label as check_name,
         exists (select 1 from auth.users u where u.email = addr) as ok
    from _emails e,
         lateral (values ('Patient A', e.patient_a), ('Patient B', e.patient_b),
                         ('Physio One', e.physio_one), ('Physio Two', e.physio_two)) v(label, addr)
  union all
  select 'is a physiotherapist: ' || label,
         exists (select 1 from auth.users u join public.profiles p on p.id = u.id
                  where u.email = addr and p.role = 'physiotherapist')
    from _emails e,
         lateral (values ('Physio One', e.physio_one), ('Physio Two', e.physio_two)) v(label, addr)
  union all
  select 'is a patient (not a physiotherapist): ' || label,
         exists (select 1 from auth.users u join public.profiles p on p.id = u.id
                  where u.email = addr and p.role = 'patient')
    from _emails e,
         lateral (values ('Patient A', e.patient_a), ('Patient B', e.patient_b)) v(label, addr)
  union all
  select 'Patient A is linked to exactly one record',
         (select count(*) from public.patients pt join auth.users u on u.id = pt.user_id, _emails e
           where u.email = e.patient_a) = 1
  union all
  select 'Patient B is linked to exactly one record',
         (select count(*) from public.patients pt join auth.users u on u.id = pt.user_id, _emails e
           where u.email = e.patient_b) = 1
  union all
  select 'Physio One is assigned to Patient A',
         exists (select 1 from public.physio_patient_assignments a
                   join auth.users ph on ph.id = a.physio_id
                   join public.patients pt on pt.id = a.patient_id
                   join auth.users pa on pa.id = pt.user_id, _emails e
                  where ph.email = e.physio_one and pa.email = e.patient_a and a.active)
  union all
  select 'Physio Two is assigned to Patient B',
         exists (select 1 from public.physio_patient_assignments a
                   join auth.users ph on ph.id = a.physio_id
                   join public.patients pt on pt.id = a.patient_id
                   join auth.users pb on pb.id = pt.user_id, _emails e
                  where ph.email = e.physio_two and pb.email = e.patient_b and a.active)
  union all
  select 'Physio One is NOT assigned to Patient B',
         not exists (select 1 from public.physio_patient_assignments a
                       join auth.users ph on ph.id = a.physio_id
                       join public.patients pt on pt.id = a.patient_id
                       join auth.users pb on pb.id = pt.user_id, _emails e
                      where ph.email = e.physio_one and pb.email = e.patient_b and a.active)
  union all
  select 'Physio Two is NOT assigned to Patient A',
         not exists (select 1 from public.physio_patient_assignments a
                       join auth.users ph on ph.id = a.physio_id
                       join public.patients pt on pt.id = a.patient_id
                       join auth.users pa on pa.id = pt.user_id, _emails e
                      where ph.email = e.physio_two and pa.email = e.patient_a and a.active)
) checks;
