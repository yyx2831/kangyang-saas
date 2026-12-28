-- v5.3：跨实例缓存代际号（cache epochs）
-- 背景：v5.2 起权限点改为「请求时现算」，但结果仍只缓存在**本进程**（ConcurrentHashMap + TTL）；
-- 权益缓存（v3.2，60 秒）与 token 版本缓存（v3.4，60 秒）同理。单实例够用，一旦部署两个以上实例，
-- A 实例改授权 / 换套餐 / 踢人，B 实例还按旧值放行，最长滞后一个 TTL——「立即生效」就成了「最多晚一分钟生效」。
--
-- 为什么不用 Redis pub/sub：POC 只跑一个 MySQL 容器，为此加一个 Redis 等于把部署门槛抬高一档，
-- 而且 pub/sub 是「尽力送达」，丢一条消息就退化成本地 TTL，还得另做重连与降级。
--
-- 这里的做法：把「代际号」放进库，缓存条目记下「算它时的代际号」，命中缓存前先比库里的代际号：
--   代际号一致 → 用缓存；不一致 → 重算（并记下新代际号）。
-- 真相永远在库里，所以多实例天然一致、零广播成本、无消息丢失；写路径把代际号 +1 即可。
-- 事务语义也自洽：代际号的 +1 与业务写入在同一事务里，未提交时别人读到旧代际号（配旧数据，正确），
-- 提交后读到新代际号（重算，正确），回滚则代际号也回滚——**不需要 afterCommit 补刀**。
--
-- 保留 TTL 的理由：代际号只解决「别人改了」；「时间自己走到」那一刻（授权的 effective_from 到点、
-- 订阅 end_at 到期）库里的代际号并没有变，只能靠 TTL 与「到期点对齐」兜住。两者互补，缺一不可。
CREATE TABLE IF NOT EXISTS cache_epochs (
  tenant_id BIGINT NOT NULL COMMENT '租户 id；平台通道记 0',
  scope VARCHAR(16) NOT NULL COMMENT 'perm=权限点 / entitlement=权益 / version=token 版本 / platform=平台主体',
  epoch BIGINT NOT NULL DEFAULT 0 COMMENT '代际号：缓存条目记下算它时的值，命中前比对',
  bumped_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '最近一次 +1 的时刻',
  PRIMARY KEY (tenant_id, scope)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='跨实例缓存代际号（v5.3）';
