import asyncio
import os
import socket
import struct
import ssl
import aiohttp
import websockets

# ================= تنظیمات اصلی =================
WORKER_URL = "wss://wild-dream-af11.iliaparsa098.workers.dev"  # آدرس ورکر خود را اینجا بگذارید
CLEAN_CF_IP = ""  # اختیاری: آی‌پی تمیز کلودفلر (مثلا "104.16.132.229")
LOCAL_SOCKS_HOST = "127.0.0.1"
LOCAL_SOCKS_PORT = 1080
PROXYIP_DOMAIN = "Bpb.yousef.isegaro.com"
# ================================================


def xor_bytes(data: bytes, key: bytes) -> bytes:
    """رمزنگاری و رمزگشایی سریع XOR با کلید ۱۶ بایتی"""
    if not data:
        return b""
    data_len = len(data)
    key_len = len(key)
    repeated_key = (key * (data_len // key_len + 1))[:data_len]
    return bytes(a ^ b for a, b in zip(data, repeated_key))


async def fetch_and_categorize_proxyips():
    """استعلام لیست ProxyIP و کشورها از طریق خود ورکر کلودفلر (بدون نیاز به DoH محلی)"""
    print(f"[*] در حال دریافت و دسته‌بندی ProxyIP های {PROXYIP_DOMAIN} از طریق ورکر ...")

    worker_host = WORKER_URL.replace("wss://", "").replace("ws://", "").split("/")[0]
    http_scheme = "https" if WORKER_URL.startswith("wss://") else "http"
    target_host = CLEAN_CF_IP if CLEAN_CF_IP else worker_host
    api_url = f"{http_scheme}://{target_host}/resolve-proxies?domain={PROXYIP_DOMAIN}"

    headers = {"Host": worker_host}
    ssl_ctx = ssl.create_default_context()
    if CLEAN_CF_IP:
        ssl_ctx.check_hostname = False
        ssl_ctx.verify_mode = ssl.CERT_NONE

    connector = aiohttp.TCPConnector(ssl=ssl_ctx)
    categorized = {}

    try:
        async with aiohttp.ClientSession(connector=connector) as session:
            async with session.get(api_url, headers=headers, timeout=15) as resp:
                if resp.status == 200:
                    data = await resp.json()
                    items = data.get("list", [])
                    for item in items:
                        country = item.get("country", "Unknown (??)")
                        proxy = item.get("proxy")
                        if proxy:
                            categorized.setdefault(country, []).append(proxy)
                else:
                    print(f"[!] پاسخ غیرمنتظره از ورکر: HTTP {resp.status}")
    except Exception as e:
        print(f"[!] خطا در ارتباط با ورکر برای دریافت لیست: {e}")

    return categorized


def build_init_packet(key: bytes, atype: int, host: str, port: int, proxyip_str: str) -> bytes:
    """ساخت بسته اولیه منطبق با پروتکل جدید ورکر (بدون سکرت)"""
    buf = bytearray()
    buf.append(1)  # cmd: 1 (TCP)
    buf.extend(struct.pack("!H", port))
    buf.append(atype)

    if atype == 1:  # IPv4
        buf.extend(socket.inet_aton(host))
    elif atype == 2:  # Domain
        host_bytes = host.encode("utf-8")
        buf.append(len(host_bytes))
        buf.extend(host_bytes)
    elif atype == 3:  # IPv6
        buf.extend(socket.inet_pton(socket.AF_INET6, host))

    proxy_bytes = proxyip_str.encode("utf-8")
    buf.extend(struct.pack("!H", len(proxy_bytes)))
    buf.extend(proxy_bytes)

    encrypted_body = xor_bytes(bytes(buf), key)
    return key + encrypted_body


async def handle_socks_client(reader: asyncio.StreamReader, writer: asyncio.StreamWriter, selected_proxyip: str):
    """مدیریت هر اتصال ورودی به پروکسی محلی SOCKS5"""
    ws = None
    try:
        header = await reader.readexactly(2)
        ver, nmethods = header[0], header[1]
        if ver != 5:
            writer.close()
            return
        await reader.readexactly(nmethods)
        writer.write(b"\x05\x00")
        await writer.drain()

        req = await reader.readexactly(4)
        ver, cmd, _, socks_atype = req[0], req[1], req[2], req[3]
        if cmd != 1:
            writer.write(b"\x05\x07\x00\x01\x00\x00\x00\x00\x00\x00")
            await writer.drain()
            writer.close()
            return

        if socks_atype == 1:
            raw_addr = await reader.readexactly(4)
            target_host = socket.inet_ntoa(raw_addr)
            worker_atype = 1
        elif socks_atype == 3:
            domain_len = (await reader.readexactly(1))[0]
            target_host = (await reader.readexactly(domain_len)).decode("utf-8")
            worker_atype = 2
        elif socks_atype == 4:
            raw_addr = await reader.readexactly(16)
            target_host = socket.inet_ntop(socket.AF_INET6, raw_addr)
            worker_atype = 3
        else:
            writer.close()
            return

        target_port = struct.unpack("!H", await reader.readexactly(2))[0]

        key = os.urandom(16)
        init_packet = build_init_packet(key, worker_atype, target_host, target_port, selected_proxyip)

        ws_kwargs = {
            "subprotocols": ["chat.v2"],
            "ping_interval": 20,
            "ping_timeout": 20,
            "max_size": None,
        }

        if CLEAN_CF_IP:
            clean_host = WORKER_URL.replace("wss://", "").replace("ws://", "").split("/")[0]
            ssl_ctx = ssl.create_default_context()
            ws_kwargs["host"] = CLEAN_CF_IP
            ws_kwargs["server_hostname"] = clean_host
            ws_kwargs["ssl"] = ssl_ctx

        ws = await websockets.connect(WORKER_URL, **ws_kwargs)

        await ws.send(init_packet)
        ack_enc = await asyncio.wait_for(ws.recv(), timeout=10)
        if not isinstance(ack_enc, bytes) or len(ack_enc) != 16:
            raise ConnectionError("Invalid handshake ACK from worker")

        writer.write(b"\x05\x00\x00\x01\x00\x00\x00\x00\x00\x00")
        await writer.drain()

        async def local_to_ws():
            try:
                while True:
                    data = await reader.read(32768)
                    if not data:
                        break
                    await ws.send(xor_bytes(data, key))
            except Exception:
                pass
            finally:
                try:
                    await ws.close()
                except Exception:
                    pass

        async def ws_to_local():
            try:
                async for message in ws:
                    if isinstance(message, bytes) and message:
                        decrypted = xor_bytes(message, key)
                        writer.write(decrypted)
                        await writer.drain()
            except Exception:
                pass
            finally:
                try:
                    writer.close()
                except Exception:
                    pass

        await asyncio.gather(local_to_ws(), ws_to_local())

    except Exception:
        try:
            writer.write(b"\x05\x05\x00\x01\x00\x00\x00\x00\x00\x00")
            await writer.drain()
        except Exception:
            pass
    finally:
        if ws:
            try:
                await ws.close()
            except Exception:
                pass
        try:
            writer.close()
        except Exception:
            pass


async def main():
    if "your-worker-name" in WORKER_URL:
        print("[!] هشدار: لطفاً ابتدا آدرس WORKER_URL را در بالای فایل کد تنظیم کنید!")
        return

    categorized = await fetch_and_categorize_proxyips()
    if not categorized:
        print(f"[!] دریافت لیست ناموفق بود؛ دامنه {PROXYIP_DOMAIN} مستقیماً به ورکر سپرده می‌شود.")
        selected_proxyip = PROXYIP_DOMAIN
    else:
        print("\n=== دسته‌بندی ProxyIP ها بر اساس کشور ===")
        countries = sorted(categorized.keys())
        for idx, c in enumerate(countries, 1):
            print(f"  {idx}. {c} -> [{len(categorized[c])} IP]")
        print(f"  0. استفاده ترکیبی از همه کشورها")

        choice = input("\nشماره کشور مورد نظر را وارد کنید (پیش‌فرض 0): ").strip()
        if choice.isdigit() and 1 <= int(choice) <= len(countries):
            chosen_country = countries[int(choice) - 1]
            selected_list = categorized[chosen_country][:8]
            selected_proxyip = ",".join(selected_list)
            print(f"[+] کشور انتخاب شده: {chosen_country}")
        else:
            all_ips = [ip for sublist in categorized.values() for ip in sublist]
            selected_proxyip = ",".join(all_ips[:8])
            print("[+] حالت ترکیبی انتخاب شد.")

        print(f"[+] ProxyIP های فعال ارسال‌شده به ورکر:\n    {selected_proxyip}\n")

    server = await asyncio.start_server(
        lambda r, w: handle_socks_client(r, w, selected_proxyip),
        LOCAL_SOCKS_HOST,
        LOCAL_SOCKS_PORT
    )

    print(f"[*] پروکسی SOCKS5 آماده است روی: {LOCAL_SOCKS_HOST}:{LOCAL_SOCKS_PORT}")
    print("[*] برای توقف برنامه Ctrl+C را بزنید.")

    async with server:
        await server.serve_forever()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        print("\n[*] برنامه متوقف شد.")
