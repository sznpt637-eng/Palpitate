"""One USB import into SeventAgent. Never accept a credential in a command line.

Windows: python usb-amap.py                  # hidden interactive entry
         python usb-amap.py --clipboard      # explicit opt-in, Windows clipboard
         python usb-amap.py --test-emulator  # only generates a random test value
"""
import argparse
import base64
import ctypes
import getpass
import hashlib
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import time

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa


ROOT = Path(__file__).resolve().parent.parent
PKG = "cn.seventzs.agent"
CERT = "1a05308a8496ae9364078bbdf87d868d47ffbc9513e6b642fc196917cb9b9c2d"
SDK = ROOT / ".android-sdk"
if not SDK.exists():
    SDK = Path(os.environ.get("ANDROID_HOME", ""))
ADB = str(SDK / "platform-tools" / "adb.exe")
SIGNER = str(SDK / "build-tools" / "35.0.0" / "lib" / "apksigner.jar")


class ImportStopped(Exception):
    """Only static, non-sensitive warnings may reach the terminal."""


def require(condition, message):
    if not condition:
        raise ImportStopped(message)


def run(*args):
    p = subprocess.run(list(args), stdin=subprocess.DEVNULL, capture_output=True,
                       timeout=80 if "install" in args else 16, check=False, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    require(p.returncode == 0, "无法完成连接，请确认 USB、手机解锁状态和 Android 工具版本。")
    return p.stdout.decode("utf-8", errors="replace").strip()


def reveal_clipboard_key():
    # Only Unicode text. Do not read clipboard history, images, file lists or rich formats.
    require(sys.platform == "win32", "剪贴板模式需要 Windows。")
    user = ctypes.windll.user32
    kernel = ctypes.windll.kernel32
    user.GetClipboardData.restype = ctypes.c_void_p
    kernel.GlobalLock.argtypes = [ctypes.c_void_p]
    kernel.GlobalLock.restype = ctypes.c_void_p
    kernel.GlobalUnlock.argtypes = [ctypes.c_void_p]
    kernel.GlobalSize.argtypes = [ctypes.c_void_p]
    kernel.GlobalSize.restype = ctypes.c_size_t
    require(user.OpenClipboard(None), "无法读取剪贴板，请稍后重试。")
    try:
        handle = user.GetClipboardData(13)
        require(handle and 66 <= kernel.GlobalSize(handle) <= 512, "请只复制高德 Web 服务 Key。")
        ptr = kernel.GlobalLock(handle)
        require(ptr, "请在本机重新复制高德 Web 服务 Key。")
        try:
            value = ctypes.wstring_at(ptr, min(96, kernel.GlobalSize(handle)//2)).split("\0", 1)[0]
        finally:
            kernel.GlobalUnlock(handle)
    finally:
        user.CloseClipboard()
    return value.strip()


def choose_target(qa):
    if qa:
        selector = ("-s", "emulator-5582")
        require("Sevent05QA" in run(ADB, *selector, "emu", "avd", "name").splitlines(),
                "测试只允许使用指定的空白模拟器。")
    else:
        # -d selects one directly connected USB device, never a TCP endpoint or emulator.
        serial = run(ADB, "-d", "get-serialno")
        require(serial and not serial.startswith("emulator-") and ":" not in serial, "未找到唯一的 USB 真机。")
        devices = run(ADB, "devices", "-l").splitlines()
        ids = [re.search(r"\btransport_id:(\d+)", row) for row in devices
               if row.split()[:2] == [serial, "device"]]
        require(len(ids) == 1 and ids[0], "USB 真机未授权，或无法唯一识别。")
        selector = ("-t", ids[0].group(1))

    def shell(*args):
        return run(ADB, *selector, "shell", *args)
    require(shell("am", "get-current-user") == "0", "导入仅支持手机主用户。")
    emulated = shell("getprop", "ro.kernel.qemu") == "1" or shell("getprop", "ro.hardware") in ("ranchu", "goldfish")
    require(emulated == qa, "已拒绝设备类型不匹配的导入。")
    if not qa:
        require(shell("getprop", "ro.product.model") == "2407FRK8EC" and
                shell("getprop", "ro.product.device") == "rothko", "目标不是预期的 Redmi，已停止。")
    def install(path):
        return run(ADB, *selector, "install", "-r", "--user", "0", str(path))
    shell.install_release = install
    return shell


def verify_app(shell, file, upgrade=False):
    require(file.is_file(), "缺少待核对的个人助手安装包。")
    report = run("java", "-jar", SIGNER, "verify", "--verbose", "--print-certs", str(file))
    require("certificate SHA-256 digest: " + CERT in report and "Number of signers: 1" in report,
            "安装包签名不是预期的个人助手签名。")
    def installed_hash():
        path = shell("pm", "path", "--user", "0", PKG)
        require(re.fullmatch(r"package:/data/app/[\w~=./+-]+/cn\.seventzs\.agent-[\w~=.+-]+/base\.apk", path),
                "未找到预期的安装包路径。")
        return shell("sha256sum", path[len("package:"):]).split()[0]
    candidate = hashlib.sha256(file.read_bytes()).hexdigest()
    require(candidate == "2adfbadc9a4053198237e3f645aab8ef565cf76e25a64794c2ae3c4c43d900ef",
            "当前工具仅支持已验收的 v0.6.0。")
    device_digest = installed_hash()
    if device_digest != candidate and upgrade:
        require(device_digest in {
            "9d5b587536f8c23c9007e2374a5f2d9b1e79da53eb2c724a9c1d9204e1c2405b",
            "0b00ca414eba6353f51bc958e8c3cea1b61fd63379d1a0f51813536ebc8376b1",
            "eb8444c282ed65515427f9fe0568d5d4ef45c5582fc219337be8a845f60e0b21",
            "fd29eb21d9333526e713206d3dad5b251802afd38fa6b80d7e7086d037c21f07",
            "1d83d7da262dc17c3d374deae741ae154fe124ba86abb7ef301c185a49971e46",
            "79478feacc35859d8cf61ffbad3e65289dfb02c48d089cc2ed6b0bba7ec78189",
            "90b3e7954413e6919691b48d7d9ecb330885bd535952e25f46064e6c4903d24e",
            "b880abadc7739eafbfc760bf7536ab54606d8d38196c3210d6c0a88a3c0d1ea8",
            "12482b450cf4030fe4824eb72765dcd776d3d43578221d9aa5d86c864f45c0b2",
        },
                "只允许从已验收的 v0.5.1、v0.5.2、v0.5.3、v0.5.4、v0.5.5、v0.5.6、v0.5.7、v0.5.8 或 v0.5.9 覆盖更新。其他版本请先单独核对。")
        print("正在覆盖更新个人助手到 v0.6.0，不会卸载旧版。请在手机核对安装提示。", flush=True)
        require("Success" in shell.install_release(file), "安装未完成，没有读取密钥。")
        device_digest = installed_hash()
    require(device_digest == candidate, "手机安装版本与电脑不一致，请先核对并升级。")


def open_screen(shell):
    # A warm, already-open home activity would otherwise receive this as an
    # ignored new intent. Re-open the assistant form with a fresh key pair.
    status = shell("am", "start", "-W", "-f", "0x14000000", "--user", "0", "-n", PKG + "/.UsbAmap")
    require("Status: ok" in status, "无法启动导入页，请确认已解锁并允许 USB 调试。")


def broadcast(shell, action, *extra):
    return shell("am", "broadcast", "--user", "0", "--receiver-foreground",
                 "-a", PKG + ".usb." + action, "-p", PKG, *extra)


def get_phone_offer(shell):
    for _ in range(12):
        reply = broadcast(shell, "AMAP_OFFER")
        match = re.search(r'result=210,\s*data="([A-Za-z0-9_-]{350,500})"', reply)
        if match:
            data = match.group(1)
            key = serialization.load_der_public_key(base64.urlsafe_b64decode(data + "=" * (-len(data) % 4)))
            require(isinstance(key, rsa.RSAPublicKey) and key.key_size == 2048 and
                    key.public_numbers().e == 65537, "手机临时公钥不符合预期。")
            return key
        time.sleep(.5)
    raise ImportStopped("手机没有返回临时公钥。请解锁手机并确认导入页在前台。")


def seal(key, text):
    require(re.fullmatch(r"[0-9a-fA-F]{32}", text), "凭据格式不符，没有传输。请只复制 32 位高德 Web 服务 Key。")
    sealed = key.encrypt(b"amap-web-v1:" + text.encode("ascii"), padding.OAEP(
        mgf=padding.MGF1(algorithm=hashes.SHA256()), algorithm=hashes.SHA256(), label=None))
    return base64.urlsafe_b64encode(sealed).decode("ascii").rstrip("=")


def main():
    parser = argparse.ArgumentParser()
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--clipboard", action="store_true")
    group.add_argument("--menu", action="store_true")
    group.add_argument("--test-emulator", action="store_true")
    parser.add_argument("--install", action="store_true", help="只允许已验收的 v0.5.1、v0.5.2、v0.5.3、v0.5.4、v0.5.5、v0.5.6、v0.5.7、v0.5.8 或 v0.5.9 升级至 v0.6.0")
    parser.add_argument("--apk", type=Path, default=ROOT / "apk" / "SeventAgent-v0.6.0.apk")
    args = parser.parse_args()
    if args.menu:
        print("个人助手 v0.6.0   高德地图 USB 导入")
        print("请解锁 Redmi K70 Ultra，用数据线接入并允许这台电脑调试。")
        print("此工具可从本项目 v0.5.1、v0.5.2、v0.5.3、v0.5.4、v0.5.5、v0.5.6、v0.5.7、v0.5.8 或 v0.5.9 覆盖升级至 v0.6.0，会关闭助手未保存的草稿。")
        print("只会填入高德密钥，联网、保存和授权均由你在手机上确认。")
        print("[1] 本地隐藏输入密钥。请等输入提示后再粘贴。")
        print("[2] 读取当前剪贴板。请先复制高德 Web 服务 Key。")
        print("[Q] 取消并退出")
        mode = input("请选择 1 / 2 / Q   ").strip()
        if mode not in ("1", "2"):
            print("已取消，没有连接设备或读取密钥。")
            return
        args.clipboard = mode == "2"
    shell = choose_target(args.test_emulator)
    require(not (args.test_emulator and args.install), "测试不使用真机安装模式。")
    verify_app(shell, args.apk, args.install)
    print("已核对设备、签名与安装包。", flush=True)
    open_screen(shell)
    public = get_phone_offer(shell)
    print("手机导入页准备就绪。", flush=True)
    if args.test_emulator:
        text = secrets.token_hex(16)
    elif args.clipboard:
        text = reveal_clipboard_key()
    else:
        require(sys.stdin.isatty(), "请在本机交互式终端里输入密钥。")
        text = getpass.getpass("请在本机输入高德 Web 服务 Key（不回显） ").strip()
    packet = seal(public, text)
    del text
    reply = broadcast(shell, "AMAP_SEALED", "--es", "sealed", packet)
    require('result=211, data="STAGED"' in reply, "未收到手机确认，未重试。请检查手机导入页。")
    print("已加密填入。请在手机核对高德域名，再点「检查并获取工具」。")
    if args.test_emulator:
        require("result=211" not in broadcast(shell, "AMAP_SEALED", "--es", "sealed", packet),
                "测试失败，重复传输未被拒绝。")
        print("模拟器一次性导入测试通过，未访问高德。")


if __name__ == "__main__":
    try:
        main()
    except ImportStopped as exc:
        print(str(exc), file=sys.stderr)
        sys.exit(1)
    except (Exception, KeyboardInterrupt):
        print("导入已中止。没有输出密钥、设备标识或原始日志。", file=sys.stderr)
        sys.exit(2)
