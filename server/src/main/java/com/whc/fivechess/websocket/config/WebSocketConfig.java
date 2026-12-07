package com.whc.fivechess.websocket.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.server.standard.ServerEndpointExporter;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

@Configuration
public class WebSocketConfig
{
    /**
     * 默认的会话空闲上限：多久没收到客户端数据就认定连接已死、由容器主动关闭。
     *
     * <p>必须大于「心跳超时 + 房间失联宽限期」（默认 30 秒 + 5 分钟 = 5.5 分钟）：
     * 移动端切后台时心跳会被浏览器节流到每分钟一次，甚至整段暂停，这个窗口是留给
     * 用户切回页面后原地恢复对局的；空闲上限若小于它，用户切走几十秒就会先被断开，
     * 再经断线宽限期退出房间——等于把「切后台不掉局」的设计直接废掉。</p>
     *
     * <p>取 10 分钟（实际值由 {@link #resolveMaxSessionIdleMs()} 按配置推导，低于安全值会自动抬高）：
     * 此时房间早已由 {@code sweepStaleRooms} 回收（见 SocketServer），连接被关闭只是补上
     * 最后一步清理，不会打断任何还在宽限期内的人。客户端可见状态下每 10 秒一次心跳，
     * 真的活着就几乎不可能触发。</p>
     */
    private static final long DEFAULT_MAX_SESSION_IDLE_MS = 10 * 60 * 1000L;

    /**
     * 自动推导时在「心跳超时 + 房间失联宽限」之外再留的余量：
     * 保证容器一定是在业务侧做完退房/清理之后才掐断连接，而不是抢在前面。
     */
    private static final long IDLE_SAFETY_MARGIN_MS = 60 * 1000L;

    //下面三个只用于推导容器空闲上限；业务侧 SocketServer 读的是同一组配置项
    /** 心跳超时（毫秒）：服务端超过该时长没收到该用户的任何消息，即临时移出在线列表 */
    @Value("${fivechess.ws.heartbeat-timeout-ms:30000}")
    private long heartbeatTimeoutMs;

    /** 房间失联宽限（毫秒）：心跳超时后再等这么久仍无活动，才把该玩家退出房间 */
    @Value("${fivechess.ws.room-stale-grace-ms:300000}")
    private long roomStaleGraceMs;

    /** 显式指定容器空闲上限（毫秒）：0 表示按上面两项自动推导 */
    @Value("${fivechess.ws.max-session-idle-ms:0}")
    private long configuredMaxSessionIdleMs;

   // web socket的配置
    @Bean
    public ServerEndpointExporter serverEndpointExporter(){
        return new ServerEndpointExporter();
    }

    /**
     * WebSocket 消息缓冲区上限。
     *
     * <p>这两个值不是「消息多大就临时分配多大」，而是 Tomcat 在每条连接的
     * {@code WsFrameBase} 构造时按配置值一次性分配、并常驻到连接关闭为止。
     * 所以它们乘以连接数就是纯常驻内存，与流量、房间数、有没有人聊天都无关：
     * 600 条连接下，文本 64KB + 二进制 64KB 的旧配置要占约 112MB 堆。</p>
     *
     * <p>本项目入站只有 {@code onMessage(String, Session, String)} 一种签名，
     * 前端也只发 JSON 字符串，没有任何二进制入站消息，因此二进制缓冲区给 1KB
     * 只是形式上的兜底（真收到超限的二进制帧会以 1009 关闭）。文本缓冲区按业务
     * 最长消息（聊天上限 2000 字符 ≈ 6KB）留足余量设 16KB。两者都只约束
     * 「客户端发上来」的方向，服务端下发的房间列表、棋谱走
     * {@code WsRemoteEndpointImplBase}，不受这里影响。</p>
     */
    @Bean
    public ServletServerContainerFactoryBean createWebSocketContainer(){
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        //文本接收缓冲区 16KB（原为 64KB）。
        //Tomcat 在每条连接的 WsFrameBase 构造时就按该值分配 CharBuffer（char 占 2 字节，
        //64K 字符 = 128KB/连接），并不是按消息临时分配、发完就还给 GC。300 个房间满员时
        //600 条连接常驻约 75MB 堆——512MB 实例上这是压垮内存的主因之一，降到 16KB 后降到约 18MB。
        //够用的依据：聊天长度上限 MAX_CHAT_LENGTH=2000 字符，2000 个中文按 UTF-8 约 6KB，
        //这里留了 2.7 倍余量。注意两者是绑定的：若以后调大聊天上限，这里必须同步调大。
        //另外该值只限制「客户端发上来」的消息；服务端下发的房间列表、棋谱等走发送路径
        //(WsRemoteEndpointImplBase)，不受它约束。超限时容器以 1009 关闭连接，
        //前端只会表现为掉线重连、看不到任何提示，所以不能贴着业务上限设。
        container.setMaxTextMessageBufferSize(16 * 1024);
        //二进制接收缓冲区 1KB（原为 64KB）。
        //同样按连接常驻（ByteBuffer，1 字节/元素）：64KB × 600 连接 = 38MB 纯浪费。
        //本项目入站只有 String 一种签名，前端只发 JSON 字符串，没有任何二进制消息，
        //所以这里只需一个形式上的兜底值；真收到超限的二进制帧会以 1009 关闭。
        //如果以后加了「发送棋谱/图片」这类二进制入站，需要按新载荷大小重新调这个值。
        container.setMaxBinaryMessageBufferSize(1 * 1024);
        // 半开连接的兜底：TCP 没有 FIN/RST 时 @OnClose/@OnError 都不会触发，
        // 会话与业务侧的登记表会永久滞留；容器这一层按「多久没收到数据」兜底关闭，
        // 业务层另有 sweepDeadConnections 按自己的活动时间表做同一件事
        container.setMaxSessionIdleTimeout(resolveMaxSessionIdleMs());
        return container;
    }

    /**
     * 解析容器空闲上限：显式配置优先，否则用 10 分钟默认值；
     * 但无论哪种都不允许小于「心跳超时 + 房间失联宽限 + 60 秒余量」。
     *
     * <p>这条下限是硬约束而不是建议：一旦小于它，容器会在业务侧的宽限期结束前就掐断连接，
     * 用户切后台接个电话回来对局已经没了，而日志里看不出任何异常。之前把这里写死成 90 秒
     * 就踩过这个坑（表现为「切后台必掉线」），所以现在改成算出来的值再兜一道。
     * 配置被夹取时会打一行日志，避免「我明明配了却没生效」的困惑。</p>
     */
    private long resolveMaxSessionIdleMs(){
        long required = heartbeatTimeoutMs + roomStaleGraceMs + IDLE_SAFETY_MARGIN_MS;
        long wanted = configuredMaxSessionIdleMs > 0 ? configuredMaxSessionIdleMs : DEFAULT_MAX_SESSION_IDLE_MS;
        if(wanted < required){
            System.out.println("容器空闲上限 " + wanted + "ms 小于『心跳超时 " + heartbeatTimeoutMs
                    + " + 房间失联宽限 " + roomStaleGraceMs + " + 余量 " + IDLE_SAFETY_MARGIN_MS
                    + "』= " + required + "ms，已按 " + required + "ms 生效，避免切后台的对局被容器提前断开");
            return required;
        }
        return wanted;
    }
}
