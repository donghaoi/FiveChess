package com.whc.fivechess;

import com.whc.fivechess.component.ModerationService;
import com.whc.fivechess.websocket.component.SocketServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 大厅广播里「管理员标记」的查库行为。
 *
 * <p>背景：房间卡片要对每个房间的双方判定管理员身份。在线成员的账号在鉴权时已缓存，
 * 断线宽限期内的成员则要回退查库；300 个满员房间一轮广播最坏 600 次 selectById，
 * 足以把连接池占满。修复方式是按 userId 缓存账号名、120 秒内只回源一次。</p>
 *
 * <p>这里用反射直接验证缓存行为（与 RoomTeardownTests 一致的做法），重点看两个不变式：
 * ① 同一离线成员连续判定多次只查一次库；② 管理员标记的<b>结果</b>不受缓存影响，
 * 换配置仍能立刻生效（缓存的是账号名，不是结论）。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LobbyAdminLookupTests {

    @Autowired
    private JdbcTemplate jdbc;

    private Method isAdminPlayer;
    private Field cacheField;
    private AtomicLong queries;
    private long originalTtl;

    @BeforeEach
    void setUp() throws Exception {
        isAdminPlayer = SocketServer.class.getDeclaredMethod("isAdminPlayer", String.class);
        isAdminPlayer.setAccessible(true);
        cacheField = SocketServer.class.getDeclaredField("offlineLoginCache");
        cacheField.setAccessible(true);
        Field q = SocketServer.class.getDeclaredField("offlineLoginQueries");
        q.setAccessible(true);
        queries = (AtomicLong) q.get(null);
        Field ttl = SocketServer.class.getDeclaredField("adminLoginCacheMs");
        ttl.setAccessible(true);
        originalTtl = ttl.getLong(null);
        //导入依赖后 static 字段才非空；先确认，否则后续用例失败信息会指向「查询次数为 0」这种二手现象
        Field moderation = SocketServer.class.getDeclaredField("moderationService");
        moderation.setAccessible(true);
        assertNotNull(moderation.get(null), "Spring 未注入 ModerationService，管理员判定会直接短路");
        cache().clear();
    }

    @AfterEach
    void tearDown() throws Exception {
        Field ttl = SocketServer.class.getDeclaredField("adminLoginCacheMs");
        ttl.setAccessible(true);
        ttl.setLong(null, originalTtl);
        cache().clear();
    }

    @Test
    void 离线成员连续判定只回源一次() throws Exception {
        String userId = anyUserId();
        //模拟「连接已断、房间还在」：在线账号表里没有这个人
        SocketServer.onlineUserLoginMap.remove(userId);
        cache().clear();

        long before = queries.get();
        for (int i = 0; i < 50; i++) {
            assertFalse(admin(userId), "普通账号不应被判为管理员");
        }
        assertEquals(1L, queries.get() - before,
                "50 次判定应只查库 1 次，实际 " + (queries.get() - before) + " 次");
    }

    @Test
    void 缓存过期后重新回源() throws Exception {
        String userId = anyUserId();
        SocketServer.onlineUserLoginMap.remove(userId);
        cache().clear();
        setTtl(120 * 1000L);

        long before = queries.get();
        admin(userId);
        admin(userId);
        assertEquals(1L, queries.get() - before, "有效期内多次判定应只回源一次");

        //改 TTL 不会回溯已写入的过期时间，先清缓存才能观察「过期后重新回源」
        setTtl(0L);
        cache().clear();
        admin(userId);
        admin(userId);
        assertEquals(3L, queries.get() - before,
                "过期后每次判定都应重新回源，实际共 " + (queries.get() - before) + " 次");
    }

    @Test
    void 在线成员判定不查库() throws Exception {
        String userId = anyUserId();
        String login = jdbc.queryForObject("SELECT login FROM user WHERE id = ?", String.class,
                Integer.valueOf(userId));
        SocketServer.onlineUserLoginMap.put(userId, login);
        try {
            long before = queries.get();
            for (int i = 0; i < 10; i++) {
                assertFalse(admin(userId));
            }
            assertEquals(0L, queries.get() - before, "在线成员的账号已缓存，不应再查库");
        } finally {
            SocketServer.onlineUserLoginMap.remove(userId);
        }
    }

    @Test
    void 管理员标记不受缓存影响() throws Exception {
        String userId = anyUserId();
        String login = jdbc.queryForObject("SELECT login FROM user WHERE id = ?", String.class,
                Integer.valueOf(userId));
        SocketServer.onlineUserLoginMap.remove(userId);
        cache().clear();

        assertFalse(admin(userId), "当前配置下该账号不是管理员");

        //关键不变式：缓存的是「账号名」而不是「是否管理员」的结论。
        //把管理员名单改成该账号后，即便当前还在缓存有效期内，也必须立刻判为管理员——
        //否则改配置要等缓存过期才生效，卡片上的标记会滞后。
        String original = moderation().getAdminLogin();
        try {
            moderation().setAdminLoginValue(login);
            assertTrue(admin(userId), "命中缓存时也必须按当前管理员名单实时比较");
        } finally {
            moderation().setAdminLoginValue(original);
        }
        assertFalse(admin(userId), "名单改回后应立即不再判为管理员");
    }

    @Test
    void 非法或已删除的用户不抛异常且不固化结论() throws Exception {
        cache().clear();
        long before = queries.get();

        assertFalse(admin("not-a-number"), "非法 id 应安全返回 false");
        assertFalse(admin("not-a-number"), "非法 id 再次判定仍应安全返回 false");
        assertEquals(2L, queries.get() - before,
                "查询失败的结果不应写进缓存，否则一次数据库抖动会被固化成 120 秒的错误标记");

        //库里不存在的数字 id：可以缓存 null 账号名，但依旧是 false
        assertFalse(admin("2147483000"));
        assertFalse(admin("2147483000"));
    }

    @Test
    void 缓存条目达到上限时会清理且不整表抖动() throws Exception {
        Class<?> entryType = Class.forName("com.whc.fivechess.websocket.component.SocketServer$CachedLogin");
        Constructor<?> ctor = entryType.getDeclaredConstructor(String.class, long.class);
        ctor.setAccessible(true);
        Field limitField = SocketServer.class.getDeclaredField("OFFLINE_LOGIN_CACHE_LIMIT");
        limitField.setAccessible(true);
        int limit = limitField.getInt(null);

        Map<String, Object> cache = cache();
        cache.clear();
        long expired = System.currentTimeMillis() - 1000L;
        for (int i = 0; i < limit + 5; i++) {
            cache.put("seed-" + i, ctor.newInstance(null, expired));
        }

        //触发上限分支：应清掉过期条目，而不是无限增长
        admin(anyUserId());
        assertTrue(cache.size() <= limit,
                "缓存条目应受上限约束，实际 " + cache.size() + " > " + limit);
    }

    // ---------- 工具 ----------

    private boolean admin(String userId) throws Exception {
        return (Boolean) isAdminPlayer.invoke(null, userId);
    }

    private ModerationService moderation() throws Exception {
        Field f = SocketServer.class.getDeclaredField("moderationService");
        f.setAccessible(true);
        return (ModerationService) f.get(null);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> cache() throws Exception {
        return (Map<String, Object>) cacheField.get(null);
    }

    private void setTtl(long ms) throws Exception {
        Field ttl = SocketServer.class.getDeclaredField("adminLoginCacheMs");
        ttl.setAccessible(true);
        ttl.setLong(null, ms);
    }

    /**
     * 任取一个非管理员的真实用户 id。
     *
     * <p>原本直接 queryForObject 取「任意普通账号」，隐含依赖「库里已经有人注册过」——空库（全新部署、
     * 刚执行完建库脚本）上跑测试会直接 EmptyResultDataAccessException 挂掉 5 个用例，属于测试自身
     * 的环境依赖，不是产品问题。这里改成：没有普通账号就先造一个探针账号再取，用完删掉。</p>
     */
    private String anyUserId() {
        List<Integer> ids = jdbc.queryForList(
                "SELECT id FROM user WHERE LOWER(login) <> LOWER(?) ORDER BY id LIMIT 1",
                Integer.class, "admin");
        if (ids.isEmpty()) {
            jdbc.update("INSERT INTO user(login, name, password, register_time) VALUES(?,?,?,?)",
                    PROBE_LOGIN, PROBE_LOGIN, "x", "2026-01-01 00:00:00");
            ids = jdbc.queryForList("SELECT id FROM user WHERE login = ? LIMIT 1",
                    Integer.class, PROBE_LOGIN);
        }
        assertFalse(ids.isEmpty(), "库里应至少有一个普通账号");
        return String.valueOf(ids.get(0));
    }

    /** 空库时临时插入的探针账号，测试结束删掉 */
    private static final String PROBE_LOGIN = "lobbyprobe";

    @AfterAll
    void dropProbeUser() {
        jdbc.update("DELETE FROM user WHERE login = ?", PROBE_LOGIN);
    }
}
