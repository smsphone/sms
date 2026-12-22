#!/usr/bin/env python3
"""Релиз «Сообщения» (app.phoneapps.sms): подписанный APK + manifest.json для самообновления.

    python3 scripts/release.py stage            # папка dist/<tag>/ из готового APK (после ./gradlew assembleRelease)
    python3 scripts/release.py publish [--remote origin] [--notes FILE] [--staged dist/<tag>]

stage проверяет APK до того, как он попадёт в релиз:
  - apksigner verify --print-certs: подпись цела и сертификат подписи — ровно наш (SHA-256 ниже);
  - aapt2 dump badging: имя пакета и versionCode совпадают с app/build.gradle.kts.
apksigner и aapt2 берутся из $ANDROID_HOME/build-tools/35.0.0 (или ANDROID_SDK_ROOT, local.properties).

manifest.json: {"apps": {"app.phoneapps.sms": {versionCode, versionName, file, sha256, size, abis}}} — его читает update/Updater.kt.
abis — свой APK для каждого процессора: {"arm64-v8a": {file, sha256, size}, "armeabi-v7a": {…}}; file/sha256/size верхнего уровня —
APK для версий приложения, которые про abis ещё не знают.
publish кладёт APK, manifest.json, TAG, COMMIT и NOTES.md отдельным коммитом в ветку release-upload и пушит её;
релиз создаёт GitHub Actions (.github/workflows/release.yml) и удаляет ветку. Рабочее дерево не трогается.
COMMIT — SHA коммита main, из которого собран APK (stage записывает его при чистом рабочем дереве): на него ставится метка релиза.
"""
import argparse, hashlib, json, os, re, shutil, subprocess, sys, zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PKG = "app.phoneapps.sms"
NAME = "sms"  # имя файла в релизе: sms-<версия>.apk
ABIS = ("arm64-v8a", "armeabi-v7a")
DEFAULT = "universal"  # какой APK получают версии до 0.7.2 (им нужен общий: они бывают и на 32-битных телефонах)
BUILD_TOOLS = "35.0.0"
# SHA-256 сертификата ключа релизов. Другой ключ — другое приложение: обновление не встанет поверх установленного.
CERT_SHA256 = "0be385716977b7b667b2466b8aea6b704b9aefeea4b973c3116c9a675230797e"


def version():
    g = (ROOT / "app/build.gradle.kts").read_text()
    code = int(re.search(r"versionCode\s*=\s*(\d+)", g).group(1))
    name = re.search(r'versionName\s*=\s*"([^"]+)"', g).group(1)
    return code, name


def sdk_dir():
    for v in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(v):
            return Path(os.environ[v])
    lp = ROOT / "local.properties"
    if lp.exists():
        m = re.search(r"^sdk\.dir=(.+)$", lp.read_text(), re.M)
        if m:
            return Path(m.group(1).strip())
    sys.exit("не найден Android SDK: задайте ANDROID_HOME")


def tool(name):
    p = sdk_dir() / "build-tools" / BUILD_TOOLS / name
    if not p.exists():
        sys.exit(f"нет {p}: поставьте build-tools {BUILD_TOOLS}")
    return str(p)


def run(*args):
    r = subprocess.run(args, capture_output=True, text=True)
    if r.returncode != 0:
        sys.exit(f"{Path(args[0]).name}: {r.stderr.strip() or r.stdout.strip()}")
    return r.stdout


def verify_apk(apk, code, variant):
    """Подпись, сертификат, пакет, versionCode и процессор; при любом расхождении — выход с ошибкой."""
    out = run(tool("apksigner"), "verify", "--print-certs", str(apk))
    certs = set(re.findall(r"certificate SHA-256 digest: ([0-9a-f]{64})", out))
    if certs != {CERT_SHA256}:
        sys.exit(f"{apk.name}: подписан не ключом релизов (сертификаты: {', '.join(sorted(certs)) or 'нет'})")
    badging = run(tool("aapt2"), "dump", "badging", str(apk))
    m = re.search(r"package: name='([^']+)' versionCode='(\d+)'", badging)
    if not m or m.group(1) != PKG or int(m.group(2)) != code:
        sys.exit(f"{apk.name}: в APK {m.groups() if m else '?'}, ожидалось ({PKG}, {code})")
    libs = {n.split("/")[1] for n in zipfile.ZipFile(apk).namelist() if n.startswith("lib/")}
    if variant in ABIS and libs != {variant} or variant not in ABIS and not libs >= set(ABIS):
        sys.exit(f"{apk.name}: библиотеки для {sorted(libs)}, а файл — для {variant}")


def stage():
    code, name = version()
    built = {v: ROOT / f"app/build/outputs/apk/release/app-{v}-release.apk" for v in dict.fromkeys((*ABIS, DEFAULT))}
    for v, apk in built.items():
        if not apk.exists():
            sys.exit(f"нет {apk}: сначала ./gradlew assembleRelease")
        verify_apk(apk, code, v)
    tag = "v" + name
    out = ROOT / "dist" / tag
    out.mkdir(parents=True, exist_ok=True)
    for old in out.glob("*.apk"):  # остатки прошлой подготовки не должны попасть в релиз
        old.unlink()
    # Коммит, из которого собран APK: на него релиз поставит метку. При незакоммиченных правках его не знаем.
    if git("status", "--porcelain").strip():
        (out / "COMMIT").unlink(missing_ok=True)
        print("есть незакоммиченные изменения: COMMIT не записан", file=sys.stderr)
    else:
        (out / "COMMIT").write_text(git("rev-parse", "HEAD"))
    files = {}
    for v, apk in built.items():
        dst = out / f"{NAME}-{name}-{v}.apk"
        shutil.copyfile(apk, dst)
        data = dst.read_bytes()
        files[v] = {"file": dst.name, "sha256": hashlib.sha256(data).hexdigest(), "size": len(data)}
    man = {"apps": {PKG: {"versionCode": code, "versionName": name, **files[DEFAULT], "abis": {v: files[v] for v in ABIS}}}}
    (out / "manifest.json").write_text(json.dumps(man, ensure_ascii=False, indent=2) + "\n")
    print(out)
    return out, tag


def git(*args, inp=None):
    return subprocess.run(["git", *args], cwd=ROOT, input=inp, capture_output=True, check=True,
                          text=isinstance(inp, str) or inp is None).stdout


def blob(data):
    return git("hash-object", "-w", "--stdin", inp=data).strip() if isinstance(data, str) else \
        subprocess.run(["git", "hash-object", "-w", "--stdin"], cwd=ROOT, input=data, capture_output=True, check=True).stdout.decode().strip()


def check_staged(out):
    man = json.loads((out / "manifest.json").read_text())
    if list(man["apps"]) != [PKG]:
        sys.exit(f"в manifest.json должно быть одно приложение {PKG}")
    a = man["apps"][PKG]
    for v, f in {DEFAULT: a, **a["abis"]}.items():
        apk = out / f["file"]
        data = apk.read_bytes()
        if hashlib.sha256(data).hexdigest() != f["sha256"] or len(data) != f["size"]:
            sys.exit(f"{f['file']} не совпадает с manifest.json")
        verify_apk(apk, a["versionCode"], v)
    return out, out.name


def publish(remote, notes, staged=None):
    git("fetch", "-q", remote, "main")
    if git("rev-parse", "HEAD").strip() != git("rev-parse", "FETCH_HEAD").strip():
        sys.exit(f"сначала git push {remote} main: релиз ставит метку на main")
    if staged:  # уже подготовленная папка dist/<tag>/ (APK собран раньше из закоммиченного кода)
        out, tag = check_staged(Path(staged).resolve())
    else:
        if git("status", "--porcelain").strip():
            sys.exit("есть незакоммиченные изменения: релиз собирается только из закоммиченного кода")
        out, tag = stage()
    head = git("rev-parse", "HEAD").strip()
    built = (out / "COMMIT").read_text().strip() if (out / "COMMIT").exists() else head
    if not re.fullmatch(r"[0-9a-f]{40}", built) or \
            subprocess.run(["git", "merge-base", "--is-ancestor", built, head], cwd=ROOT).returncode != 0:
        sys.exit(f"COMMIT {built}: такого коммита нет в main")
    rows = [f"100644 blob {blob(p.read_bytes())}\t{p.name}" for p in sorted(out.iterdir()) if p.name != "COMMIT"]
    rows.append(f"100644 blob {blob(tag + chr(10))}\tTAG")
    rows.append(f"100644 blob {blob(built + chr(10))}\tCOMMIT")
    rows.append(f"100644 blob {blob(Path(notes).read_text() if notes else '')}\tNOTES.md")
    wf = git("rev-parse", "HEAD:.github/workflows/release.yml").strip()
    wf_tree = git("mktree", inp=f"100644 blob {wf}\trelease.yml\n").strip()
    gh_tree = git("mktree", inp=f"040000 tree {wf_tree}\tworkflows\n").strip()
    rows.append(f"040000 tree {gh_tree}\t.github")
    tree = git("mktree", inp="\n".join(rows) + "\n").strip()
    commit = git("commit-tree", tree, "-m", f"release {tag}").strip()
    subprocess.run(["git", "push", "--force", remote, f"{commit}:refs/heads/release-upload"], cwd=ROOT, check=True)
    print(f"{tag}: загружено, релиз выложит GitHub Actions")


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("cmd", choices=["stage", "publish"])
    ap.add_argument("--remote", default="origin"); ap.add_argument("--notes"); ap.add_argument("--staged")
    a = ap.parse_args()
    if a.cmd == "stage":
        stage()
    else:
        publish(a.remote, a.notes, a.staged)
