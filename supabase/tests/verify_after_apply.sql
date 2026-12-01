-- Read-only checks of the invitation migration AFTER you applied it to Kinetism-Dev.
-- Paste into the SQL editor and press Run. It changes nothing (SELECT only).
-- Every row must say OK. Any PROBLEM: stop, do not run the live tests, send me the table.
--
-- This replaces the pgTAP structure checks, which cannot run without a local
-- database. It does NOT test behaviour (claiming, limits, concurrency): the live
-- tests do that.

select check_name, case when ok then 'OK' else 'PROBLEM' end as result
from (
  select 'table exists: ' || t as check_name,
         to_regclass('public.' || t) is not null as ok
    from unnest(array['patient_invites', 'patient_invite_attempts', 'patient_invite_audit']) t
  union all
  select 'row level security on: ' || c.relname, c.relrowsecurity
    from pg_class c join pg_namespace n on n.oid = c.relnamespace
   where n.nspname = 'public'
     and c.relname in ('patient_invites', 'patient_invite_attempts', 'patient_invite_audit')
  union all
  select 'policy exists: ' || p, exists (select 1 from pg_policies
                                          where schemaname = 'public' and policyname = p)
    from unnest(array['invites_select', 'invite_audit_select', 'patients_insert']) p
  union all
  select 'patients_insert requires a physiotherapist and no login',
         exists (select 1 from pg_policies
                  where schemaname = 'public' and tablename = 'patients'
                    and policyname = 'patients_insert' and cmd = 'INSERT'
                    and with_check like '%is_physio%' and with_check like '%user_id IS NULL%')
  union all
  select 'definer function with empty search_path: ' || f,
         exists (select 1 from pg_proc p join pg_namespace n on n.oid = p.pronamespace
                  where n.nspname = 'public' and p.proname = f and p.prosecdef
                    and p.proconfig @> array['search_path=""'])
    from unnest(array['create_patient_invite', 'revoke_patient_invite', 'claim_patient_invite']) f
  union all
  select 'anon cannot execute ' || f, not has_function_privilege('anon', 'public.' || f, 'EXECUTE')
    from unnest(array['create_patient_invite(uuid)', 'revoke_patient_invite(uuid)',
                      'claim_patient_invite(text)']) f
  union all
  select 'signed-in users can execute ' || f,
         has_function_privilege('authenticated', 'public.' || f, 'EXECUTE')
    from unnest(array['create_patient_invite(uuid)', 'revoke_patient_invite(uuid)',
                      'claim_patient_invite(text)']) f
  union all
  select 'no API writes on ' || t || ' for ' || r,
         not (has_table_privilege(r, 'public.' || t, 'INSERT')
              or has_table_privilege(r, 'public.' || t, 'UPDATE')
              or has_table_privilege(r, 'public.' || t, 'DELETE'))
    from unnest(array['patient_invites', 'patient_invite_attempts', 'patient_invite_audit']) t,
         unnest(array['anon', 'authenticated']) r
  union all
  select 'attempt log unreadable for ' || r,
         not has_table_privilege(r, 'public.patient_invite_attempts', 'SELECT')
    from unnest(array['anon', 'authenticated']) r
  union all
  select 'token hash unreadable for ' || r,
         not has_column_privilege(r, 'public.patient_invites', 'token_hash', 'SELECT')
    from unnest(array['anon', 'authenticated']) r
  union all
  select 'invitation rows readable only by columns, not whole table for authenticated',
         not has_table_privilege('authenticated', 'public.patient_invites', 'SELECT')
  union all
  select 'unique: patients.user_id (one login, one record)',
         exists (select 1 from pg_index i join pg_class c on c.oid = i.indrelid
                   join pg_attribute a on a.attrelid = c.oid and a.attnum = any (i.indkey)
                  where c.relname = 'patients' and i.indisunique and a.attname = 'user_id'
                    and i.indnatts = 1)
  union all
  select 'unique: patient_invites.token_hash',
         exists (select 1 from pg_index i join pg_class c on c.oid = i.indrelid
                   join pg_attribute a on a.attrelid = c.oid and a.attnum = any (i.indkey)
                  where c.relname = 'patient_invites' and i.indisunique
                    and a.attname = 'token_hash' and i.indnatts = 1)
  union all
  select 'one active invitation per patient (partial unique index)',
         exists (select 1 from pg_indexes
                  where schemaname = 'public' and indexname = 'patient_invites_one_active')
) checks
order by 2 desc, 1;
