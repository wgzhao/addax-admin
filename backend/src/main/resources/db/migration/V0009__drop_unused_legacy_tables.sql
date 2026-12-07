-- Drop unused legacy tables carried over in the baseline snapshot (issue #192).
-- V0001__baseline.sql is immutable (verified by SHA-256 checksum on startup), so cleanup must be
-- an append-only migration.
-- - leader_election: replaced by Redis-backed MasterElectionService.
-- - notification: legacy SMS/IM table replaced by user_notification and alert_* tables.
-- - groups / group_authorities / group_members: unused Spring Security group schema
--   (JdbcUserDetailsManager runs with enableGroups=false).

drop table if exists public.group_authorities;
drop table if exists public.group_members;
drop table if exists public.groups;
drop table if exists public.leader_election;
drop table if exists public.notification;

-- Orphan sequences not owned by a dropped column in V0001.
drop sequence if exists public.group_members_id_seq;
drop sequence if exists public.groups_id_seq;
drop sequence if exists public.leader_election_id_seq;
drop sequence if exists public.notification_id_seq;
