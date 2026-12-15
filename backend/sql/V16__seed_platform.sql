-- =============================================================
-- V16 多租户种子：平台租户 + 系统级管理员
-- 依据：docs/开发文档.md 7.24.5，docs/数据库设计.md 4.0，需求变化 RC-010
-- 说明：
--   1) 本期不迁移存量数据，只预置平台租户与系统管理员；
--   2) 业务租户不预置，由平台接口开通或测试用例动态创建；
--   3) 幂等：重复执行不产生重复记录，不覆盖已修改的密码与状态；
--   4) 系统管理员：admin / Sd123456（BCrypt 密文见下，首次登录后请立即改密）；
--   5) 执行：mysql -u root -p -D servicedesk_ai < V16__seed_platform.sql
-- =============================================================

-- -------------------------------------------------------------
-- 1. 平台租户：type=PLATFORM，有且仅有一条，不可停用或删除
-- -------------------------------------------------------------
INSERT INTO `tenant` (`code`, `name`, `type`, `status`, `remark`)
SELECT 'platform', '平台', 'PLATFORM', 'ACTIVE', '平台自身记录，不参与租户列表与生命周期操作'
 WHERE NOT EXISTS (SELECT 1 FROM `tenant` WHERE `code` = 'platform');

-- -------------------------------------------------------------
-- 2. 系统级管理员：归属平台租户，角色 PLATFORM_ADMIN
--    密码明文 Sd123456，BCrypt 密文由 BCryptPasswordEncoder 生成
-- -------------------------------------------------------------
INSERT INTO `sys_user` (`tenant_id`, `username`, `password_hash`, `display_name`, `role`, `status`)
SELECT t.`id`, 'admin', '$2a$10$9K3KZ3opPwQvTNox.uKRBORY8Lqv8dnJsx4adGS9yZbwBmeUXzEAK', '系统管理员', 'PLATFORM_ADMIN', 1
  FROM `tenant` t
 WHERE t.`code` = 'platform'
   AND NOT EXISTS (
       SELECT 1 FROM `sys_user` u
        WHERE u.`tenant_id` = t.`id` AND u.`username` = 'admin'
   );
