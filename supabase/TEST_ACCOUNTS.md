# Setting up the four synthetic test accounts (beginner guide)

These accounts are **fake**. They exist only so the automatic live tests can check
that the database keeps people's data apart. Never use a real name, a real email
address of a patient, or real patient data.

You will create **four logins**, then run **one script** that gives them roles.
Everything is done in the Supabase website, in the **Kinetism-Dev** project only.

## Before you start

1. Open <https://supabase.com/dashboard> and sign in.
2. Click the project called **Kinetism-Dev**. Look at the address bar: it must
   contain `jyibhybrxxvkwbhzxqmk`. If it does not, you are in the wrong project:
   stop.

## Step 1. Choose four fake emails and four passwords

Use addresses that cannot receive real mail, for example:

| Who | Suggested email |
| --- | --- |
| Patient A | `patient-a@example.test` |
| Patient B | `patient-b@example.test` |
| Physio One | `physio-one@example.test` |
| Physio Two | `physio-two@example.test` |

Make up four **different, long passwords** (12+ characters). Keep them in a password
manager or a private note. **Do not paste them into the chat with Claude.** You will
type them only into your own terminal in step 4.

## Step 2. Create the four logins (click path)

Repeat these clicks **four times**, once per account:

1. In the left sidebar click the **Authentication** icon (a person with a shield).
2. Click **Users** (under *Manage*).
3. Click the green **Add user** button (top right), then **Create new user**.
4. Type the **Email address** and the **Password**.
5. Tick **Auto Confirm User** (so no email is needed).
6. Click **Create user**.

The user now appears in the list. After the fourth one, the list must show all four emails.

## Step 3. Give the accounts their roles (one script)

1. In the left sidebar click **SQL Editor** (the `>_` icon).
2. Click **+ New query** (or the plus button).
3. On your computer open the file
   `supabase/tests/setup_test_accounts.sql`, select everything, copy it, and paste
   it into the SQL editor.
4. Near the top, check the four emails match what you created. Change them if not.
5. Click **Run** (bottom right, or press Ctrl+Enter).
6. A result table appears at the bottom. **Every row must say `OK`.**

If a row says `PROBLEM`, the most common causes are a typo in an email, or a login
that was not created. Fix that, and press **Run** again. The script is safe to run
repeatedly.

## Step 4. Give your terminal the logins (nothing goes into chat)

Open **PowerShell** on your computer, then run this, typing each email and password
when asked (passwords are hidden as you type):

```powershell
cd <your clone of the repository>\apps\kinetism_desktop
foreach ($r in 'PATIENT_A','PATIENT_B','PHYSIO_ONE','PHYSIO_TWO') {
  Set-Item "env:KINETISM_TEST_${r}_EMAIL" (Read-Host "$r email")
  $s = Read-Host "$r password" -AsSecureString
  Set-Item "env:KINETISM_TEST_${r}_PASSWORD" ([System.Net.NetworkCredential]::new('', $s).Password)
}
```

These values exist only in that PowerShell window. Closing it forgets them.

## Step 5. Run the read-only check first

```powershell
cargo test live_00 -- --ignored --nocapture
```

This test **writes nothing**. It checks the four roles, that each patient has exactly
one record, and that Physio One looks after Patient A only. If it fails, the message
tells you which step above to repeat.

Only after it passes, ask Claude to continue. The other live tests **create synthetic
rows** in Kinetism-Dev, so they need your confirmation first.

## Stuck?

* "Invalid login credentials": the email or password typed in step 4 is wrong, or
  *Auto Confirm User* was not ticked in step 2 (open the user in the list and confirm it).
* "set KINETISM_TEST_…": step 4 was done in a different PowerShell window.
* The script's result says a login is missing: the email in step 3 differs from step 2.

## Later: removing test data

Test runs leave synthetic rows behind. `supabase/tests/cleanup_live_test_data.sql`
lists exactly what it would remove and does nothing unless you change three things
in it. Read its header first. Do not run it until you have reviewed the list.
