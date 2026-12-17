-- Node concurrency weights are now edited from system settings instead of each node's env file.
-- The value is a JSON object mapping the heartbeat host name to a weight in [0.0, 1.0].
insert into public.sys_item (dict_code, item_key, item_value, remark)
values (1000, 'NODE_WEIGHTS', '{}', '节点并发权重（主机名到权重的 JSON 对象）')
on conflict (dict_code, item_key) do nothing;
