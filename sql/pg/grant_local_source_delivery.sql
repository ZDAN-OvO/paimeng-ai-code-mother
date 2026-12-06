-- 在本地 Java 数据库用表所有者运行，并用 psql -v runtime_role=... 指定 Java 登录角色。
BEGIN;
GRANT SELECT ON public.app_source_legacy_delivery TO :"runtime_role";
GRANT UPDATE (preview_secret) ON public.app_source_legacy_delivery TO :"runtime_role";
COMMIT;
