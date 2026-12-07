package com.whc.fivechess;

import com.whc.fivechess.websocket.component.SocketServer;
import com.whc.fivechess.websocket.domain.Room;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 房间被拆除时的收尾约定（纯内存用例，不依赖 Spring / 数据库）。
 *
 * <p>观战者的 {@code playerRoomMap} 与房内玩家共用一张表，房间一旦从 {@code roomMap} 移除，
 * 若只清 {@code spectators} 而不解除关联、不通知，观战端会永远停在只读棋盘上：
 * 点任何操作都只得到「房间已不存在」，而且这条幽灵关联要等他自己点退出才消失。
 * 这类问题不会报错、不会崩，只在「房主另建房间 / 孤儿房间回收」时悄悄发生，因此固化成用例。</p>
 */
class RoomTeardownTests {

    @AfterEach
    void cleanUp() {
        SocketServer.roomMap.clear();
        SocketServer.playerRoomMap.clear();
    }

    /** 解散房间时：清空观战名单、摘掉仍在本房的关联、不动已经改去别处的人 */
    @Test
    void releaseSpectatorsOnlyTouchesItsOwnRoom() throws Exception {
        Room room = new Room();
        room.setId("room-A");
        room.getSpectators().put("sp-here", "守在本房的观战者");
        room.getSpectators().put("sp-moved", "已经去了别处的人");
        SocketServer.roomMap.put(room.getId(), room);
        SocketServer.playerRoomMap.put("sp-here", room.getId());
        SocketServer.playerRoomMap.put("sp-moved", "room-B");

        Method release = SocketServer.class.getDeclaredMethod("releaseSpectators", Room.class, String.class);
        release.setAccessible(true);
        release.invoke(new SocketServer(), room, "房间已解散");

        assertTrue(room.getSpectators().isEmpty(), "解散后观战名单必须清空");
        assertFalse(SocketServer.playerRoomMap.containsKey("sp-here"), "仍在本房的观战者应解除关联");
        assertEquals("room-B", SocketServer.playerRoomMap.get("sp-moved"),
                "已经改去别处的观战者，不能被摘掉新房间的关联");
    }

    /** 孤儿房间回收：房间、观战名单、观战者关联三者一起清干净 */
    @Test
    void orphanCleanupClearsRoomAndSpectators() throws Exception {
        Room orphan = new Room();
        orphan.setId("room-orphan");
        orphan.setPlayerId1("100");            // 玩家本身已不在 playerRoomMap 里 → 判为孤儿
        orphan.getSpectators().put("sp-1", "旁观者");
        SocketServer.roomMap.put(orphan.getId(), orphan);
        SocketServer.playerRoomMap.put("sp-1", orphan.getId());

        Method cleanup = SocketServer.class.getDeclaredMethod("cleanupOrphanRooms");
        cleanup.setAccessible(true);
        cleanup.invoke(new SocketServer());

        assertNull(SocketServer.roomMap.get("room-orphan"), "没有任何有效玩家的房间必须被回收");
        assertTrue(orphan.getSpectators().isEmpty(), "回收房间时观战名单必须清空");
        assertFalse(SocketServer.playerRoomMap.containsKey("sp-1"),
                "房间都不在了，观战者不能还挂在它上面");
    }

    /** 有玩家仍关联着的房间不会被误回收，观战者也保持原样 */
    @Test
    void liveRoomIsNotCollected() throws Exception {
        Room live = new Room();
        live.setId("room-live");
        live.setPlayerId1("200");
        live.getSpectators().put("sp-2", "旁观者");
        SocketServer.roomMap.put(live.getId(), live);
        SocketServer.playerRoomMap.put("200", live.getId());
        SocketServer.playerRoomMap.put("sp-2", live.getId());

        Method cleanup = SocketServer.class.getDeclaredMethod("cleanupOrphanRooms");
        cleanup.setAccessible(true);
        cleanup.invoke(new SocketServer());

        assertTrue(SocketServer.roomMap.containsKey("room-live"), "有玩家在的房间不得被回收");
        assertEquals(1, live.getSpectators().size(), "房间没被拆除时观战名单不应被动过");
        assertEquals(live.getId(), SocketServer.playerRoomMap.get("sp-2"));
    }
}
