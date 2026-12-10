// DemuConnect 中继服务：局域网不可达时，让两台已配对设备通过公网服务器互通。
//
// 只做字节转发，不解析内容；真实性与加密仍由客户端自行校验。
//
// 协议（每次连接第一行，UTF-8，以 \n 结尾）：
//
//	DEMU1 pair <selfId> <peerId> <token> [tag]
//	    请求一条双向字节管道；双方互相到达即配对，两边都收到 "READY\n"，
//	    之后服务器盲转发字节。tag 用来在同一对设备之间区分多条通道
//	    （链路本身 / 屏幕视频 / 屏幕控制 / 文件传输），缺省为 link。
//	DEMU1 presence <selfId> - <token>
//	    登记在线，回 "PEER <0|1>\n"（对端是否在线），随后这条连接当推送通道用：
//	      EVENT ONLINE  <peerId>          对端上线
//	      EVENT OFFLINE <peerId>          对端下线
//	      EVENT WAIT    <peerId> <tag>    对端正在等一条 tag 通道，请主动配过去
//	    客户端用 "PING\n" 续活（回 "PONG\n"），"BYE\n" 主动退出。
package main

import (
	"bufio"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"strings"
	"sync"
	"time"
)

const (
	maxLineBytes = 512
	presenceTTL  = 20 * time.Second
	pairTimeout  = 20 * time.Second
)

type waiter struct {
	conn    net.Conn
	reader  *bufio.Reader
	selfID  string
	peerID  string
	tag     string
	arrived time.Time
}

// presenceWriter 保证同一条 presence 连接上不会有两条消息交织写入。
type presenceWriter struct {
	mu         sync.Mutex
	conn       net.Conn
	superseded bool
}

func (w *presenceWriter) send(line string) {
	w.mu.Lock()
	defer w.mu.Unlock()
	_, _ = w.conn.Write([]byte(line + "\n"))
}

type relay struct {
	token     string
	mu        sync.Mutex
	waiting   map[string]*waiter         // "self|tag" -> 等待中
	presence  map[string]time.Time       // selfId -> 最近活跃
	presenceC map[string]*presenceWriter // selfId -> 推送通道
	pairedCnt  int64
	turn       map[string]turnEntry // 客户端 UDP 源地址 -> 会话
	turnByPair map[turnKey]*net.UDPAddr
}

func main() {
	addr := flag.String("addr", ":8443", "监听地址")
	token := flag.String("token", os.Getenv("DEMU_RELAY_TOKEN"), "共享口令，留空表示不校验")
	flag.Parse()

	r := &relay{
		token:     *token,
		waiting:   make(map[string]*waiter),
		presence:  make(map[string]time.Time),
		presenceC:  make(map[string]*presenceWriter),
		turn:       map[string]turnEntry{},
		turnByPair: map[turnKey]*net.UDPAddr{},
	}

	ln, err := net.Listen("tcp", *addr)
	if err != nil {
		log.Fatalf("listen %s: %v", *addr, err)
	}
	log.Printf("demu relay listening on %s (token check: %v)", *addr, r.token != "")

	go r.janitor()
	go r.serveProbeUDP(*addr)

	for {
		conn, err := ln.Accept()
		if err != nil {
			log.Printf("accept: %v", err)
			continue
		}
		go r.handle(conn)
	}
}

// serveProbeUDP 充当极简 STUN：客户端发一行 "DEMU1 probe"，
// 服务器把它自己看到的外网 IP:端口回过去。P2P 打洞靠这个地址。
func (r *relay) serveProbeUDP(hostport string) {
	_, portStr, err := net.SplitHostPort(hostport)
	if err != nil || portStr == "" {
		log.Printf("probe: bad addr %s", hostport)
		return
	}
	addr, err := net.ResolveUDPAddr("udp", ":"+portStr)
	if err != nil {
		log.Printf("probe: resolve: %v", err)
		return
	}
	conn, err := net.ListenUDP("udp", addr)
	if err != nil {
		log.Printf("probe: listen udp %s: %v", addr, err)
		return
	}
	log.Printf("probe udp listening on %s", addr)
	go r.serveTurnUDP(conn, r.token)
	buf := make([]byte, 1500)
	for {
		n, remote, err := conn.ReadFromUDP(buf)
		if err != nil {
			continue
		}
		line := strings.TrimSpace(string(buf[:n]))
		if !strings.HasPrefix(line, "DEMU1 probe") {
			continue
		}
		reply := fmt.Sprintf("PROBE %s %d\n", remote.IP.String(), remote.Port)
		_, _ = conn.WriteToUDP([]byte(reply), remote)
	}
}

func (r *relay) janitor() {
	ticker := time.NewTicker(10 * time.Second)
	for range ticker.C {
		now := time.Now()
		r.mu.Lock()
		for k, w := range r.waiting {
			if now.Sub(w.arrived) > pairTimeout {
				delete(r.waiting, k)
				_ = w.conn.Close()
			}
		}
		for id, seen := range r.presence {
			if now.Sub(seen) > presenceTTL {
				delete(r.presence, id)
				if w, ok := r.presenceC[id]; ok {
					delete(r.presenceC, id)
					_ = w.conn.Close()
				}
				// 记录过期必须广播，否则对方会一直以为它还在线。
				r.broadcastOffline(id)
			}
		}
		r.mu.Unlock()
	}
}

// 通道键与方向无关：只要两端是同一对设备、同一个 tag，就配成一条管道。
// 这样两端可以同时发起，不会出现各自在等对方、谁也不配上的死锁。
func key(a, b, tag string) string {
	if a > b {
		a, b = b, a
	}
	return a + "|" + b + "|" + tag
}

// notify 必须在持有 r.mu 时调用。
func (r *relay) notify(to, line string) {
	if w, ok := r.presenceC[to]; ok && w != nil {
		go w.send(line)
	}
}

func (r *relay) broadcastOffline(selfID string) {
	for id, c := range r.presenceC {
		if id != selfID && c != nil {
			go c.send("EVENT OFFLINE " + selfID)
		}
	}
}

func (r *relay) dropPresence(selfID string, w *presenceWriter) {
	if r.presenceC[selfID] == w {
		delete(r.presenceC, selfID)
	}
}

func (r *relay) handle(conn net.Conn) {
	remote := conn.RemoteAddr().String()
	reader := bufio.NewReaderSize(conn, 4096)
	_ = conn.SetReadDeadline(time.Now().Add(15 * time.Second))
	line, err := readLine(reader)
	if err != nil {
		_ = conn.Close()
		return
	}
	_ = conn.SetReadDeadline(time.Time{})
	if tcp, ok := conn.(*net.TCPConn); ok {
		_ = tcp.SetNoDelay(true)
	}

	fields := strings.Fields(line)
	if (len(fields) != 5 && len(fields) != 6) || fields[0] != "DEMU1" {
		log.Printf("%s bad handshake: %q", remote, line)
		writeLine(conn, "ERR bad-handshake")
		_ = conn.Close()
		return
	}
	mode, selfID, peerID, token := fields[1], fields[2], fields[3], fields[4]
	tag := "link"
	if len(fields) == 6 {
		tag = fields[5]
	}
	if r.token != "" && token != r.token {
		log.Printf("%s bad token self=%s", remote, selfID)
		writeLine(conn, "ERR bad-token")
		_ = conn.Close()
		return
	}
	switch mode {
	case "pair":
		if selfID == "" || peerID == "" || selfID == peerID || tag == "" {
			writeLine(conn, "ERR bad-pair")
			_ = conn.Close()
			return
		}
		r.handlePair(conn, reader, selfID, peerID, tag)
	case "presence":
		r.handlePresence(conn, reader, selfID, peerID)
	default:
		writeLine(conn, "ERR bad-mode")
		_ = conn.Close()
	}
}

func writeLine(conn net.Conn, line string) {
	_, _ = conn.Write([]byte(line + "\n"))
}

func readLine(reader *bufio.Reader) (string, error) {
	line, err := reader.ReadString('\n')
	if err != nil {
		return "", err
	}
	line = strings.TrimRight(line, "\r\n")
	if len(line) > maxLineBytes {
		return "", fmt.Errorf("handshake too long")
	}
	return line, nil
}

func (r *relay) handlePair(conn net.Conn, reader *bufio.Reader, selfID, peerID, tag string) {
	// 两个方向算出来是同一个键，所以后到的一方会直接配上前一方。
	selfKey := key(selfID, peerID, tag)

	r.mu.Lock()
	// 这个键与方向无关，所以“同键的旧连接”可能是两种情况：
	//   1) 同一台设备重试 —— 顶掉旧的；
	//   2) 对方已经在等 —— 直接配成一条管道。
	// 以前不分情况一律顶掉，等于每来一条新连接就把对面正在等的那条踢掉，
	// 两端轮流互相踢，永远配不上（日志里 paired 一直是 0，连接越堆越多）。
	if other, ok := r.waiting[selfKey]; ok && other != nil {
		delete(r.waiting, selfKey)
		if other.selfID != selfID {
			r.mu.Unlock()
			r.pipePair(conn, reader, other, selfID, peerID, tag)
			return
		}
		_ = other.conn.Close()
	}
	r.waiting[selfKey] = &waiter{
		conn:    conn,
		reader:  reader,
		selfID:  selfID,
		peerID:  peerID,
		tag:     tag,
		arrived: time.Now(),
	}
	// 让对方（如果在线）知道有人在等这条通道，它才知道该主动配过来。
	r.notify(peerID, fmt.Sprintf("EVENT WAIT %s %s", selfID, tag))
	w := r.waiting[selfKey]
	r.mu.Unlock()
	// 对端可能在后台被冻结、或者刚换网没读到事件，所以每隔几秒重推一次，
	// 直到这条等待被配上或超时——避免「一边在等、一边压根不知道」。
	go r.repushWait(selfKey, w)
}

func (r *relay) repushWait(key string, w *waiter) {
	ticker := time.NewTicker(3 * time.Second)
	defer ticker.Stop()
	for range ticker.C {
		r.mu.Lock()
		cur, ok := r.waiting[key]
		alive := ok && cur == w
		if alive {
			r.notify(w.peerID, fmt.Sprintf("EVENT WAIT %s %s", w.selfID, w.tag))
		}
		r.mu.Unlock()
		if !alive {
			return
		}
	}
}

func (r *relay) pipePair(a net.Conn, ar *bufio.Reader, b *waiter, aSelf, bSelf, tag string) {
	r.mu.Lock()
	r.pairedCnt++
	count := r.pairedCnt
	r.mu.Unlock()
	log.Printf("paired #%d tag=%s %s <-> %s", count, tag, aSelf, bSelf)

	writeLine(a, "READY")
	writeLine(b.conn, "READY")

	var wg sync.WaitGroup
	wg.Add(2)
	copySide := func(dst net.Conn, src io.Reader, from, to string) {
		defer wg.Done()
		n, err := io.Copy(dst, src)
		log.Printf("closed %s -> %s (%d bytes, %v)", from, to, n, err)
		_ = dst.Close()
	}
	go copySide(a, b.reader, bSelf, aSelf)
	go copySide(b.conn, ar, aSelf, bSelf)
	wg.Wait()
}

func (r *relay) handlePresence(conn net.Conn, reader *bufio.Reader, selfID, peerID string) {
	writer := &presenceWriter{conn: conn}
	now := time.Now()

	r.mu.Lock()
	if old, ok := r.presenceC[selfID]; ok && old != nil {
		// 同 id 换网络重连（Wi-Fi→4G）：旧连接还挂着但已经死了，
		// 直接顶掉，并且不让它退出时广播“下线”，否则界面会闪一下离线。
		old.superseded = true
		_ = old.conn.Close()
	}
	r.presence[selfID] = now
	r.presenceC[selfID] = writer
	online := false
	if peerID != "" && peerID != "-" {
		if seen, ok := r.presence[peerID]; ok && now.Sub(seen) < presenceTTL {
			online = true
		}
		if _, ok := r.waiting[key(selfID, peerID, "link")]; ok {
			online = true
		}
	}
	// 通知已在线的好友：本设备上线了。
	for id, c := range r.presenceC {
		if id != selfID && c != nil {
			go c.send("EVENT ONLINE " + selfID)
		}
	}
	// 本机是刚连上的，把当前在线的其它设备补报给它，否则要等对方重新登记才知道。
	onlineIDs := make([]string, 0, len(r.presenceC))
	for id := range r.presenceC {
		if id != selfID {
			onlineIDs = append(onlineIDs, id)
		}
	}
	// 已经有通道在等我，登录时补一条，避免错过登录前的 EVENT WAIT。
	for _, w := range r.waiting {
		if w != nil && w.peerID == selfID {
			go writer.send(fmt.Sprintf("EVENT WAIT %s %s", w.selfID, w.tag))
		}
	}
	r.mu.Unlock()

	for _, id := range onlineIDs {
		go writer.send("EVENT ONLINE " + id)
	}

	if online {
		writeLine(conn, "PEER 1")
	} else {
		writeLine(conn, "PEER 0")
	}

	_ = conn.SetReadDeadline(time.Now().Add(presenceTTL))
	for {
		line, err := readLine(reader)
		if err != nil {
			r.mu.Lock()
			delete(r.presence, selfID)
			r.dropPresence(selfID, writer)
			if !writer.superseded {
				r.broadcastOffline(selfID)
			}
			r.mu.Unlock()
			_ = conn.Close()
			return
		}
		switch strings.TrimSpace(line) {
		case "PING":
			r.mu.Lock()
			r.presence[selfID] = time.Now()
			r.mu.Unlock()
			writer.send("PONG")
			_ = conn.SetReadDeadline(time.Now().Add(presenceTTL))
		case "BYE":
			r.mu.Lock()
			delete(r.presence, selfID)
			r.dropPresence(selfID, writer)
			if !writer.superseded {
				r.broadcastOffline(selfID)
			}
			r.mu.Unlock()
			_ = conn.Close()
			return
		}
	}
}

// —— 极简 TURN：打洞打不穿（对称 NAT）时，让两端都主动往服务器发包，
// 服务器按会话把载荷互相转发。两端的 NAT 都只认“我发出去的那个目的地”，
// 所以这条路不需要任何一端能被外部主动连上。
const turnMarker = 0x02

type turnEntry struct {
	selfID string
	peerID string
	addr   *net.UDPAddr
	seen   time.Time
}

type turnKey struct{ a, b string }

func (r *relay) serveTurnUDP(conn *net.UDPConn, token string) {
	buf := make([]byte, 1600)
	for {
		n, remote, err := conn.ReadFromUDP(buf)
		if err != nil {
			return
		}
		if n == 0 {
			continue
		}
		if buf[0] == turnMarker {
			peer, ok := r.turnPeer(remote)
			if !ok {
				continue
			}
			_, _ = conn.WriteToUDP(buf[1:n], peer)
			continue
		}
		line := strings.TrimSpace(string(buf[:n]))
		if !strings.HasPrefix(line, "DEMU1 turn ") {
			continue
		}
		fields := strings.Fields(line)
		if len(fields) < 5 {
			continue
		}
		selfID, peerID, given := fields[2], fields[3], fields[4]
		if token != "" && given != token {
			_, _ = conn.WriteToUDP([]byte("ERR BAD_TOKEN\n"), remote)
			continue
		}
		r.mu.Lock()
		r.turn[remote.String()] = turnEntry{selfID: selfID, peerID: peerID, addr: remote, seen: time.Now()}
		r.turnByPair[turnKey{selfID, peerID}] = remote
		r.mu.Unlock()
		_, _ = conn.WriteToUDP([]byte("TURN OK\n"), remote)
		log.Printf("turn: %s <-> %s from %s", selfID, peerID, remote)
	}
}

// turnPeer 找出这个 UDP 来源对应的“对方”地址。
func (r *relay) turnPeer(from *net.UDPAddr) (*net.UDPAddr, bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	entry, ok := r.turn[from.String()]
	if !ok {
		return nil, false
	}
	entry.seen = time.Now()
	r.turn[from.String()] = entry
	peer, ok := r.turnByPair[turnKey{entry.peerID, entry.selfID}]
	return peer, ok
}
