package com.tongji.relation.event;

/**
 * 构造关系事件。
 *
 * @param type       事件类型
 * @param fromUserId 触发方用户ID
 * @param toUserId   目标方用户ID
 * @param id         创建时为关系记录 ID，取消时为 outbox 事件 ID；旧取消消息可为空
 */
public record RelationEvent(
        String type,
        Long fromUserId,
        Long toUserId,
        Long id) {
}
