-- Remove the obsolete QUEUE_SIZE system config item. It only capped the manual reset-queue
-- rescan and was ignored by the normal scheduling, fillback, and manual submission paths, so it
-- no longer served a purpose after the queue moved to the DB-backed master-worker dispatcher.
delete from public.sys_item
where dict_code = 1000
  and item_key = 'QUEUE_SIZE';
