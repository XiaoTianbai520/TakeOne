# 四类节点切换前的存量影响盘点

适用于 [#122 配对契约](../api/122-four-nodes.md) 和 #125。依据 [ADR 0007](../adr/0007-rustfs-business-files.md)、[ADR 0008](../adr/0008-current-configuration-only.md)、[ADR 0014](../adr/0014-four-content-nodes.md)。本次只核对仓库结构和远程隔离测试数据，未查询业务库或业务对象。下列为需核对的范围，真实数量、归属和处置方案待单独授权。

| 对象 | 需配对的身份和内容 | 切换影响和保留要求 |
| --- | --- | --- |
| 画布与正文 | 按项目、文件 ID、修订行 ID、版本核对 workspace_file、workspace_file_revision 和 RustFS 原文。以 canvas_text_binding 核对节点、角色和正文或原件 ID，另列 private_markdown | 旧节点、端口、组装字段、候选数组、剪辑草稿可能只存在于历史 JSON。四类节点接口拒绝旧结构，禁止按路径重建或用空画布覆盖。私人附件、正文与导入原件分别保护。 |
| 旧分组 | 按每个文件及历史版本列出 `canvasGroup`、成员 `parentNode`、组内相对坐标、嵌套关系和跨组引用 | 四类节点格式不接受旧分组。移除分组或直接套用相对坐标会破坏编排和定位。保留原文件、历史、正文和媒体持有关系，不自动展平或覆盖。 |
| 主体 | personal_subject、personal_subject_part 按本人、主体 ID 和序号，canvas_subject_pin 按文件、媒体、来源，canvas_media.embedded_subject 与 asset_delete_confirmation.subject_id | 退休的保存、搜索、放入和删除入口不再操作主体。主体引用的内容可能被原素材、作品和其他人的已授权副本共同持有。旧确认令牌不能改作删除素材。 |
| 多候选与生成 | canvas_candidate_pin 的文件、节点、媒体、任务、output_index，画布的 candidates 和 selectedCandidateIndex，media_generation_task 的请求及结果、asset_item 的任务及输出序号，generation_reference 的任务或作品、ordinal、category 和 part_index | 单项、未选中项、已失去上游的参考快照均需逐一核对。不能依据下标或同名文件选出当前结果。保留生成任务、原文、作品及个人另存的授权快照。 |
| 剪辑与成片 | 逐版检查剪辑器、时间轴和草稿。核对 canvas_timeline_pin、canvas_timeline_empty_undo、canvas_media 的 timeline 字段、composition_job、composition_input、composition_output_attempt 及已发布 asset_item | 分开统计采用版本、撤销期、排队和执行中任务、失败暂存、成功作品与已交付节点。即使原片或编辑节点已删除，仍需保留作业输入、可授权成片、历史和独立副本。不能按文件名重新定位。 |
| 选材、分享和当前结果 | 按用户与操作键检查 canvas_placement、personal_save_operation，区分未确认、已完成、过期。按文件、节点、媒体和版本核对 canvas_result_binding 与 canvas_media，核对 source_asset_id、撤销期限和 export_job_id | V125 只新增列、表和索引。旧结果版本为空时不推断身份，不纳入新结果的到期回收。新放入、复制和个人保存分别持有内容，成片副本不继承作业交付身份。 |
| 权限和对象 | workspace_project_member、个人归属、所有独立持有与 live_asset_object、asset_stale_object，对应项目、素材、个人、暂存和合成分区 | 先核对全部持有者及实际字节长度、SHA-256，再判断是否存在孤立、重复、缺失或待重试对象。不得因同一字节出现多次或上游消失就释放内容。 |

## 隔离验证与处置边界

- [CutoverInventory](../../apps/server/src/test/java/com/toonflow/server/composition/CutoverInventory.java) 仅在独立测试 Schema 和对应的测试存储前缀下，比较关键表的逐行摘要和对象实读摘要。成员身份和对象键只以摘要参与对账。它没有扫描生产环境的功能。
- [CutoverManifestIntegrationTest](../../apps/server/src/test/java/com/toonflow/server/composition/CutoverManifestIntegrationTest.java) 在隔离数据中直接构造旧关联行，验证候选漂移和采用记录丢失均可发现。另测同路径换身份、复核后新增绑定、共享字节、删除失败重试和批次回滚。测试夹具不构成线上清理或修复授权。
- 切换前另行获准后，在只读一致快照上按上表列出数量、不可读项、无主项、冲突项和各方归属，保留受控的身份与摘要清单，不输出原文、个人素材、访问地址或密钥。不能解析或缺少对象的记录单列，不能按零项处理。
- 使用方须先确认受影响作品的保留与访问安排、回退快照、核验办法和精确处置清单。未确认时保留所有原记录、历史版本和字节，不在线迁移、删除或静默转换。
