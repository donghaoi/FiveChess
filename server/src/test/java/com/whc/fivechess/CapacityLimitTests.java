package com.whc.fivechess;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.whc.fivechess.support.TestWsClient;
import com.whc.fivechess.websocket.component.SocketServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 容量上限：在线人数、房间数、单房观战人数。
 *
 * <p>三个闸门的共同要求是「只拦新进入、不影响已在里面的人」，所以每个上限都配了
 * 一组正向用例（正好卡在边界时仍能成功）与一组反向用例（超一格即拒绝且状态不被破坏）。
 * 使用真实数据库与真实 WebSocket 连接，测试账号统一使用 cp 前缀，结束后清理。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CapacityLimitTests {

    private static final long TIMEOUT = 4000L;
    private static final Random RANDOM = new Random();

    @LocalServerPort
    private int port;
    @Autowired
    private TestRestTemplate rest;
    @Autowired
    private JdbcTemplate jdbc;

    private static final List<String> logins = new ArrayList<>();
    private static final Map<String, String> tokenById = new HashMap<>();

    private static TestWsClient playerA;
    private static TestWsClient playerB;
    private static TestWsClient playerC;

    private static String idA;
    private static String idB;
    private static String idC;
    private static String idD;
    private static String idE;

    @BeforeAll
    void setUp() {
        idA = registerAndLogin("cpa");
        idB = registerAndLogin("cpb");
        idC = registerAndLogin("cpc");
        idD = registerAndLogin("cpd");
        idE = registerAndLogin("cpe");
        try {
            playerA = TestWsClient.connectAuthed(port, idA, tokenById.get(idA));
            playerB = TestWsClient.connectAuthed(port, idB, tokenById.get(idB));
            playerC = TestWsClient.connectAuthed(port, idC, tokenById.get(idC));
            assertNotNull(playerA.await("auth-success", TIMEOUT), "A 应鉴权成功");
            assertNotNull(playerB.await("auth-success", TIMEOUT), "B 应鉴权成功");
            assertNotNull(playerC.await("auth-success", TIMEOUT), "C 应鉴权成功");
        } catch (Exception e) {
            throw new IllegalStateException("容量测试初始化失败：" + e.getMessage(), e);
        }
    }

    /**
     * 在线人数上限：已在线 base 人时把上限设为 base，第十一个（新用户）必须被拒，
     * 且不能把被拒的连接算进在线人数。
     */
    @Test
    @Order(1)
    void 在线人数达上限时拒绝新连接() throws Exception {
        int base = SocketServer.sessionMap.size();
        SocketServer.setMaxOnlineUsers(base);
        try {
            TestWsClient extra = TestWsClient.connectAuthed(port, idD, tokenById.get(idD));
            try {
                assertNotNull(extra.await("online-full", TIMEOUT), "超出在线人数上限应收到 online-full 提示");
                JSONObject notice = JSONUtil.parseObj(extra.ofType("online-full").get(0));
                assertEquals(429, notice.getInt("code"), "超限提示应使用 429");
                assertTrue(notice.getStr("content").contains("在线人数已满"), "提示文案应说明人数已满");
                assertTrue(extra.awaitClosed(TIMEOUT), "超限连接应被服务端关闭");
                assertNull(extra.await("auth-success", 500), "被拒连接不应再收到鉴权成功");
                assertEquals(base, SocketServer.sessionMap.size(), "被拒的连接不得计入在线人数");
            } finally {
                extra.close();
            }
        } finally {
            //后续用例需要正常连接，先放开上限；顶号用例在下一个用例里重新收紧
            SocketServer.setMaxOnlineUsers(0);
        }
    }

    /** 满员时同一账号重连（顶号）必须放行：否则满员就等于把已在线的用户锁死在旧连接上 */
    @Test
    @Order(2)
    void 满员时已在线账号重连不受限() throws Exception {
        int base = SocketServer.sessionMap.size();
        SocketServer.setMaxOnlineUsers(base);
        TestWsClient reconnected = null;
        try {
            reconnected = TestWsClient.connectAuthed(port, idA, tokenById.get(idA));
            assertNotNull(reconnected.await("auth-success", TIMEOUT), "满员时已在线账号重连应成功");
            assertEquals(base, SocketServer.sessionMap.size(), "顶号重连不应增加在线人数");
            //新连接接管账号后，旧连接应收到被顶号通知
            assertNotNull(playerA.await("kicked", TIMEOUT), "旧连接应收到 kicked");
            playerA.close();
            playerA = reconnected;
        } finally {
            SocketServer.setMaxOnlineUsers(0);
        }
    }

    /** 房间数上限：满员时建房被拒，且不能破坏已有的房间状态 */
    @Test
    @Order(3)
    void 房间数达上限时拒绝建房() throws Exception {
        int baseRooms = SocketServer.roomMap.size();
        SocketServer.setMaxRooms(baseRooms + 1);
        try {
            String roomA = createRoom(playerA, idA);
            assertNotNull(roomA, "上限还差一间时应能正常建房");
            assertEquals(baseRooms + 1, SocketServer.roomMap.size(), "建房后房间数应加一");

            int limitBefore = playerB.count("room-limit");
            playerB.send("{\"type\":\"create-room\",\"user\":" + userJson(idB) + "}");
            assertTrue(playerB.awaitCount("room-limit", limitBefore + 1, TIMEOUT), "满员时建房应收到 room-limit");
            JSONObject notice = JSONUtil.parseObj(lastOfType(playerB, "room-limit"));
            assertEquals(400, notice.getInt("code"), "建房超限提示应使用 400");
            assertTrue(notice.getStr("content").contains("房间数量已达上限"), "提示文案应说明房间数上限");
            assertEquals(baseRooms + 1, SocketServer.roomMap.size(), "被拒的建房不得留下房间");
            assertNull(SocketServer.playerRoomMap.get(idB), "被拒的用户不应被关联到任何房间");
            assertFalse(playerB.messages().stream().anyMatch(m -> m.contains("\"type\":\"create-room-success\"")),
                    "被拒的建房不应收到成功消息");

            //房主本人重建自己的房间：旧房间会解散，总数不变，必须放行（否则满员时连重开房间都做不到）
            int successBefore = playerA.count("create-room-success");
            playerA.send("{\"type\":\"create-room\",\"user\":" + userJson(idA) + "}");
            assertTrue(playerA.awaitCount("create-room-success", successBefore + 1, TIMEOUT),
                    "满员时房主重建自己的房间应放行");
            assertEquals(baseRooms + 1, SocketServer.roomMap.size(), "重建房间不应让房间总数增加");
        } finally {
            SocketServer.setMaxRooms(0);
        }
    }

    /** 单房观战人数上限：边界内可进，超一格被拒，已有观战者不受影响 */
    @Test
    @Order(4)
    void 观战人数达上限时拒绝进入() throws Exception {
        //准备一个进行中的对局：A 建房，B 加入，双方准备
        String roomId = currentRoomOf(idA);
        if (roomId == null) {
            roomId = createRoom(playerA, idA);
        }
        if (!roomId.equals(SocketServer.playerRoomMap.get(idB))) {
            joinRoom(playerB, idB, roomId);
        }
        playerA.send("{\"type\":\"info-ready\",\"content\":true,\"from\":\"" + idA + "\",\"to\":\"" + idB + "\"}");
        playerB.send("{\"type\":\"info-ready\",\"content\":true,\"from\":\"" + idB + "\",\"to\":\"" + idA + "\"}");
        long deadline = System.currentTimeMillis() + TIMEOUT;
        while (System.currentTimeMillis() < deadline
                && !"playing".equals(SocketServer.roomMap.get(roomId).getState())) {
            Thread.sleep(20);
        }
        assertEquals("playing", SocketServer.roomMap.get(roomId).getState(), "双方准备后对局应开始");

        SocketServer.setMaxSpectatorsPerRoom(1);
        try {
            playerC.send("{\"type\":\"spectate\",\"targetId\":\"" + idA + "\"}");
            assertNotNull(playerC.await("spectate-success", TIMEOUT), "上限内应能正常观战");
            assertEquals(1, SocketServer.roomMap.get(roomId).getSpectators().size(), "观战人数应为 1");

            TestWsClient extra = TestWsClient.connectAuthed(port, idD, tokenById.get(idD));
            try {
                assertNotNull(extra.await("auth-success", TIMEOUT), "新观战用户应能正常鉴权");
                extra.send("{\"type\":\"spectate\",\"targetId\":\"" + idA + "\"}");
                assertNotNull(extra.await("spectate-full", TIMEOUT), "满员时应收到 spectate-full");
                assertTrue(lastOfType(extra, "spectate-full").contains("观战人数已满"), "提示文案应说明观战人数已满");
                assertEquals(1, SocketServer.roomMap.get(roomId).getSpectators().size(), "被拒者不得挤进观战名单");
                assertFalse(playerA.messages().stream().anyMatch(m -> m.contains("\"spectatorCount\":2") && m.contains("spectate")),
                        "被拒的观战不应让房内看到人数变化");
            } finally {
                extra.close();
            }

            //上限改成 0（不限制）后，同一个用户应能进来
            SocketServer.setMaxSpectatorsPerRoom(0);
            TestWsClient again = TestWsClient.connectAuthed(port, idD, tokenById.get(idD));
            try {
                assertNotNull(again.await("auth-success", TIMEOUT), "再次连接应鉴权成功");
                again.send("{\"type\":\"spectate\",\"targetId\":\"" + idA + "\"}");
                assertNotNull(again.await("spectate-success", TIMEOUT), "上限为 0 应表示不限制");
                assertEquals(2, SocketServer.roomMap.get(roomId).getSpectators().size(), "不限制时第二名观战者应能进入");
            } finally {
                again.close();
            }
        } finally {
            SocketServer.setMaxSpectatorsPerRoom(100);
        }
    }

    /** 在线人数上限配成 0 表示不限制：不能变成「一个人都不许进」 */
    @Test
    @Order(5)
    void 上限为零表示不限制() throws Exception {
        SocketServer.setMaxOnlineUsers(0);
        SocketServer.setMaxRooms(0);
        SocketServer.setMaxSpectatorsPerRoom(0);
        TestWsClient extra = TestWsClient.connectAuthed(port, idE, tokenById.get(idE));
        try {
            assertNotNull(extra.await("auth-success", TIMEOUT), "上限为 0 时应允许任意连接");
            assertTrue(SocketServer.sessionMap.containsKey(idE), "上限为 0 时新用户应正常在线");
        } finally {
            extra.close();
        }
    }

    /**
     * 满员时的登录接口：第 N+1 个人应该在登录页就被拒（业务码 503），拿不到令牌，
     * 不用先跳进对局页再被 WebSocket 拒掉；同时已在线账号重登（顶号）必须放行，
     * 否则满员时在线用户换设备/刷新页面会把自己锁在门外。
     */
    @Test
    @Order(6)
    void 满员时登录接口直接拒绝新人() throws Exception {
        String onlineLogin = uniqueLogin("cpf");
        registerOnly(onlineLogin);
        JSONObject online = postRaw("/loginPost",
                "{\"login\":\"" + onlineLogin + "\",\"password\":\"cp123456\"}");
        assertEquals(200, online.getInt("code"), "准备用的账号应能正常登录：" + online);
        String onlineId = String.valueOf(online.getJSONObject("content").getInt("id"));
        String onlineToken = online.getJSONObject("content").getStr("token");

        TestWsClient client = TestWsClient.connectAuthed(port, onlineId, onlineToken);
        try {
            assertNotNull(client.await("auth-success", TIMEOUT), "准备用的账号应能正常在线");
            String newcomerLogin = uniqueLogin("cpg");
            registerOnly(newcomerLogin);

            //上限设成 1：此时已经有连接在线，任何「新人」都会被判为超限（与真实满员走同一条分支）
            SocketServer.setMaxOnlineUsers(1);
            JSONObject rejected = postRaw("/loginPost",
                    "{\"login\":\"" + newcomerLogin + "\",\"password\":\"cp123456\"}");
            assertEquals(503, rejected.getInt("code"), "满员时新账号登录应被拒：" + rejected);
            assertTrue(String.valueOf(rejected.getStr("message")).contains("在线人数已满"),
                    "提示应说明在线人数已满：" + rejected);
            assertNull(rejected.get("content"), "被拒的登录不得下发用户信息或令牌");
            //容量拦截发生在写登录痕迹之前：被拒的登录不能留下「最近登录时间」，
            //否则后台会以为这个从未进过对局的人登录过（与注册时间的关系也会错乱）
            List<String> trace = jdbc.queryForList(
                    "select last_login_time from user where login = ?", String.class, newcomerLogin);
            assertTrue(trace.size() == 1 && trace.get(0) == null,
                    "被在线人数上限拒绝的登录不应写入最近登录时间，实际=" + trace);

            //已在线账号重新登录不能被自己占的名额挡住
            JSONObject again = postRaw("/loginPost",
                    "{\"login\":\"" + onlineLogin + "\",\"password\":\"cp123456\"}");
            assertEquals(200, again.getInt("code"), "已在线账号重登应放行：" + again);
            assertNotNull(again.getJSONObject("content").getStr("token"), "重登应下发新令牌");
            assertTrue(SocketServer.sessionMap.containsKey(onlineId), "重登不应把已建立的连接踢掉");
        } finally {
            SocketServer.setMaxOnlineUsers(600);
            client.close();
        }
    }

    @AfterAll
    void cleanUp() throws Exception {
        //恢复默认值，避免影响其它测试类（它们共用同一组静态字段）
        SocketServer.setMaxOnlineUsers(600);
        SocketServer.setMaxRooms(200);
        SocketServer.setMaxSpectatorsPerRoom(100);

        for (TestWsClient client : new TestWsClient[]{playerA, playerB, playerC}) {
            if (client != null && !client.isClosed()) {
                try {
                    client.send("{\"type\":\"quit-room\"}");
                } catch (Exception ignored) {
                    //连接已断时忽略
                }
            }
        }
        Thread.sleep(300);
        for (TestWsClient client : new TestWsClient[]{playerA, playerB, playerC}) {
            if (client != null) {
                client.close();
            }
        }
        Thread.sleep(300);

        for (String id : new String[]{idA, idB, idC, idD, idE}) {
            if (id == null) {
                continue;
            }
            Integer uid = Integer.valueOf(id);
            for (String dataId : jdbc.queryForList(
                    "select data from record where player1 = ? or player2 = ?", String.class, uid, uid)) {
                jdbc.update("delete from game where id = ?", dataId);
            }
            jdbc.update("delete from record where player1 = ? or player2 = ?", uid, uid);
        }
        for (String login : logins) {
            jdbc.update("delete from user where login = ?", login);
        }
    }

    // ==================== 辅助方法 ====================

    private String registerAndLogin(String prefix) {
        String login = prefix + String.format("%06d", RANDOM.nextInt(1000000));
        logins.add(login);
        post("/registerPost", "{\"id\":\"" + login + "\",\"name\":\"" + login + "\",\"password\":\"cp123456\"}");
        JSONObject content = post("/loginPost",
                "{\"login\":\"" + login + "\",\"password\":\"cp123456\"}").getJSONObject("content");
        String id = String.valueOf(content.getInt("id"));
        String token = content.getStr("token");
        assertNotNull(token, "登录应下发访问令牌");
        tokenById.put(id, token);
        return id;
    }

    /** 生成一个唯一登录名并登记到清理列表（不注册、不登录） */
    private String uniqueLogin(String prefix) {
        String login = prefix + String.format("%06d", RANDOM.nextInt(1000000));
        logins.add(login);
        return login;
    }

    /** 只注册不登录：用于构造「满员时想进来的新人」 */
    private void registerOnly(String login) {
        post("/registerPost", "{\"id\":\"" + login + "\",\"name\":\"" + login + "\",\"password\":\"cp123456\"}");
    }

    private JSONObject post(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response =
                rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
        JSONObject json = JSONUtil.parseObj(response.getBody());
        assertEquals(200, json.getInt("code"), "请求 " + path + " 失败：" + response.getBody());
        return json;
    }

    /** 不校验业务码的 POST：用于预期被拒的请求（满员时登录返回 503） */
    private JSONObject postRaw(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response =
                rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
        return JSONUtil.parseObj(response.getBody());
    }

    private String createRoom(TestWsClient client, String id) throws Exception {
        int before = client.count("create-room-success");
        client.send("{\"type\":\"create-room\",\"user\":" + userJson(id) + "}");
        assertTrue(client.awaitCount("create-room-success", before + 1, TIMEOUT), "创建房间应成功");
        return JSONUtil.parseObj(lastOfType(client, "create-room-success")).getJSONObject("content").getStr("id");
    }

    private void joinRoom(TestWsClient client, String id, String roomId) throws Exception {
        int before = client.count("join-room-success");
        client.send("{\"type\":\"join-room\",\"roomId\":\"" + roomId + "\",\"user\":" + userJson(id) + "}");
        assertTrue(client.awaitCount("join-room-success", before + 1, TIMEOUT), "加入房间应成功");
    }

    private String currentRoomOf(String id) {
        return SocketServer.playerRoomMap.get(id);
    }

    private String userJson(String id) {
        return "{\"id\":\"" + id + "\",\"name\":\"" + id + "\"}";
    }

    private String lastOfType(TestWsClient client, String type) {
        List<String> messages = client.ofType(type);
        return messages.isEmpty() ? null : messages.get(messages.size() - 1);
    }
}
