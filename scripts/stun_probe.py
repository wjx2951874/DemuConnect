import socket, struct, os, sys

SERVER = "47.86.39.70"
PORT = 3478

# STUN binding request: type=0x0001, len=0, magic cookie + 12B transaction id
txn = os.urandom(12)
pkt = struct.pack(">HHI", 0x0001, 0, 0x2112A442) + txn

for fam, addr in [(socket.AF_INET, (SERVER, PORT))]:
    s = socket.socket(fam, socket.SOCK_DGRAM)
    s.settimeout(5)
    try:
        s.sendto(pkt, addr)
        data, _ = s.recvfrom(2048)
        typ, ln, cookie = struct.unpack(">HHI", data[:8])
        print("UDP reply %d bytes, type=0x%04x len=%d" % (len(data), typ, ln))
        if typ == 0x0101:
            print("STUN binding success: UDP reachable to coturn")
        else:
            print("unexpected response")
    except socket.timeout:
        print("UDP timeout: no reply (blocked or down)")
    except Exception as e:
        print("err", e)
    finally:
        s.close()
