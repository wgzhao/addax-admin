-- Track accounts that must change their password before accessing business APIs.
-- Default false so existing upgraded accounts with custom passwords are unaffected.
alter table public.users
    add column if not exists must_change_password boolean not null default false;

-- Mark seeded accounts that still carry the unmodified V0002 default password hashes.
update public.users
   set must_change_password = true
 where (username = 'admin' and password = '$2a$10$g9Zr25jZp/GcGhkxICRlMO0uHRkNc8FoZQ.r04PJS74yDCOSTDg/K')
    or (username = 'user' and password = '$2a$10$7pdkeQNqyfj/H.xSqniqDeVNCq8CnXTVNcoP0fgbzFkR53cDgF0z.');
