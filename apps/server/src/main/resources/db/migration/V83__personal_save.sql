-- 幂等记录只绑定请求与有序个人条目 ID。删除来源不影响副本，删除副本后重试也不会重建。
CREATE TABLE personal_save_operation (
    user_id bigint NOT NULL REFERENCES sys_user(id) ON DELETE CASCADE,
    operation_key varchar(128) NOT NULL,
    request_body text NOT NULL,
    saved_ids text NOT NULL,
    PRIMARY KEY (user_id, operation_key)
);
