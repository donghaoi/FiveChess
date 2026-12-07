package com.whc.fivechess;

import cn.hutool.json.JSONObject;
import com.whc.fivechess.component.AvatarService;
import com.whc.fivechess.websocket.domain.Room;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 内存治理相关的不变式（纯内存用例，不依赖 Spring / 数据库）。
 *
 * <p>两处容易被「加功能」改坏的约定：</p>
 * <ul>
 *   <li>房间系统事件有上限，且淘汰的是最早的；读出来必须是副本（管理员巡查时不能读到半截）；</li>
 *   <li>会话头像缓存有上限，且超限只分批淘汰、不整表清空（整表清空会让全服头像集中回源）。</li>
 * </ul>
 */
class MemoryHygieneTests {

    /** 房间事件：超过上限只留最新的，快照与内部队列互不影响 */
    @Test
    void roomEventsKeepNewestAndSnapshotIsCopy() throws Exception {
        Room room = new Room();
        Method addEvent = Room.class.getMethod("addEvent", JSONObject.class, int.class);
        for (int i = 1; i <= 250; i++) {
            JSONObject event = new JSONObject();
            event.put("content", "e" + i);
            addEvent.invoke(room, event, 200);
        }
        List<JSONObject> snapshot = room.eventsSnapshot();
        assertEquals(200, snapshot.size(), "超过上限后应只保留 200 条");
        assertEquals("e51", snapshot.get(0).getStr("content"), "淘汰的应是最早的");
        assertEquals("e250", snapshot.get(199).getStr("content"), "最新的应保留在末尾");

        snapshot.clear();
        assertEquals(200, room.eventsSnapshot().size(), "快照必须是副本，清空不应影响房间");
    }

    /** 会话头像缓存：有上限，且超限不是整表清空 */
    @Test
    @SuppressWarnings("unchecked")
    void sessionAvatarCacheIsBoundedWithoutFullFlush() throws Exception {
        AvatarService service = new AvatarService();
        Field field = AvatarService.class.getDeclaredField("sessionAvatars");
        field.setAccessible(true);
        Map<String, String> cache = (Map<String, String>) field.get(service);
        Method remember = AvatarService.class.getDeclaredMethod("remember", String.class, String.class);
        remember.setAccessible(true);

        int limit = 20000;
        for (int i = 0; i < limit + 50; i++) {
            remember.invoke(service, "u" + i, "/static/image/touyin.png");
        }

        assertTrue(cache.size() <= limit, "缓存条目数不得超过上限，实际 " + cache.size());
        assertTrue(cache.size() > limit / 2, "超限后不得整表清空，实际 " + cache.size());
        assertTrue(cache.containsKey("u" + (limit + 49)), "最近写入的条目必须还在");

        // 退出登录：头像与上传频率记录一并清掉
        Field uploadField = AvatarService.class.getDeclaredField("uploadRecords");
        uploadField.setAccessible(true);
        Map<String, long[]> uploads = (Map<String, long[]>) uploadField.get(service);
        uploads.put("u1", new long[]{System.currentTimeMillis(), 3L});
        service.forget("u1");
        assertFalse(cache.containsKey("u1"), "退出登录应清掉头像缓存");
        assertFalse(uploads.containsKey("u1"), "退出登录应清掉上传频率记录");
    }
}
