# Kinetism Supabase backend (proposed, not applied)

Nothing in this folder has been run against any database.

* `migrations/` version-controlled schema, grants and RLS policies.
* `tests/rls_access.test.sql` pgTAP access tests (synthetic users only).

## Setup you must do yourself

1. Create/confirm the **Kinetism-Dev** project in the Supabase Dashboard and wait until it is ready.
2. Review the migration, then approve it. Apply with `supabase link` + `supabase db push`
   (or paste it in the SQL editor). Run the pgTAP tests on a **local** stack first
   (`supabase start`, `supabase test db`).
3. Give the desktop app its **Project URL** and **Publishable key** (Dashboard, Project Settings,
   API Keys). Either set `KINETISM_SUPABASE_URL` and `KINETISM_SUPABASE_KEY`, or create
   `%APPDATA%\Kinetism\supabase.json`:

   ```json
   { "url": "https://<project-ref>.supabase.co", "publishable_key": "sb_publishable_..." }
   ```

   The app refuses a `service_role` / `sb_secret_` key. Never put a secret key or the
   database password in the app.
4. Physiotherapist accounts and therapist-patient assignments are created by a project admin
   (SQL editor), by design: nobody can grant themselves the role through the API.
   Example (replace the ids):

   ```sql
   update public.profiles set role = 'physiotherapist' where id = '<auth user id>';
   insert into public.physio_patient_assignments (physio_id, patient_id) values ('<physio id>', '<patient id>');
   update public.patients set user_id = '<patient auth user id>' where id = '<patient id>';
   ```

## Patient invitations (proposed, not applied)

* `migrations/20261201000001_patient_invites.sql` hash-only, single-use, 7-day invitation
  codes that link a patient's login to the record a physiotherapist created. It also stops
  patients from creating their own patient record. **Review, then approve before applying.**
* `tests/patient_invites.test.sql` pgTAP tests for it (local stack only; not run yet).
* `tests/setup_test_accounts.sql` + `TEST_ACCOUNTS.md` set up the four synthetic live-test accounts.
* `tests/cleanup_live_test_data.sql` dry-run-by-default cleanup of synthetic test data
  (never runs automatically; read its header before using it).

