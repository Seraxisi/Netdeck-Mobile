#!/usr/bin/env python3
"""Публикует выпуск в Telegram-канал: список изменений, а под ним файл APK (Android).

Запускается из workflow при публикации релиза (или вручную по тегу). Берёт описание релиза через API,
оставляет в нём только то, что нужно пользователям (без SHA-256, отпечатков и таблиц исходников),
переводит Markdown в Telegram-HTML и отправляет. Переменные: TELEGRAM_BOT_TOKEN, TELEGRAM_CHAT_ID, GH_TOKEN, REPO, TAG.
"""
import hashlib, html, json, os, re, subprocess, sys, urllib.request

sys.path.insert(0, os.path.dirname(__file__))
import tg_post  # noqa: E402

CUT_MARKERS = ["**Установка и проверка", "**Исходники компонентов", "SHA-256 установщика", "## Известные ограничения"]
MAX_FILE = 50 * 1024 * 1024


def md_to_html(body):
    for m in CUT_MARKERS:
        i = body.find(m)
        if i >= 0:
            body = body[:i]
    out = []
    for line in body.strip().splitlines():
        s = line.rstrip()
        if s.lstrip().startswith("|"):
            continue
        h = re.match(r"^#{1,6}\s+(.*)$", s)
        if h:
            title = h.group(1)
            if re.match(r"(?i)что нового", title):
                title = "Что нового"
            elif re.match(r"(?i)что умеет", title):
                title = "Что умеет"
            out.append("<b>" + html.escape(title, quote=False) + "</b>")
            continue
        s = re.sub(r"^\s*[-*]\s+", "• ", s)
        s = html.escape(s, quote=False)
        s = re.sub(r"`([^`]+)`", r"<code>\1</code>", s)
        s = re.sub(r"\*\*(.+?)\*\*", r"<b>\1</b>", s)
        s = re.sub(r"\[([^\]]+)\]\((https?://[^)\s]+)\)", r'<a href="\2">\1</a>', s)
        out.append(s)
    text = "\n".join(out)
    text = re.sub(r"\s*\(подпись та же\)", "", text)  # техническая деталь, пользователям не нужна
    return re.sub(r"\n{3,}", "\n\n", text).strip()


def windows_body(body):
    """Для Windows берём только раздел «Что умеет», без вступления про установщик."""
    i = body.find("## Что умеет")
    return body[i:] if i >= 0 else body


def build_text(tag, name, body, url):
    is_win = tag.startswith("win-v")
    ver = tag.split("v", 1)[1] if "v" in tag else tag
    if is_win:
        ver = re.sub(r"\s*\(.*\)$", "", ver)
        head = f"<b>NetDeck для Windows {html.escape(ver, quote=False)}</b>"
        body = windows_body(body)
    else:
        head = f"<b>NetDeck Mobile {html.escape(ver, quote=False)}</b>"
    link = f'<a href="{url}">Страница выпуска</a>'
    return f"{head}\n\n{md_to_html(body)}\n\n{'⬇️ Скачать: ' if is_win else ''}{link}"


def fetch(url, dest):
    req = urllib.request.Request(url, headers={"Accept": "application/octet-stream"})
    with urllib.request.urlopen(req, timeout=300) as r, open(dest, "wb") as f:
        while chunk := r.read(1 << 20):
            f.write(chunk)


def main():
    tag = os.environ["TAG"]
    if os.environ.get("RELEASE_JSON"):  # для проверки без сети
        rel = json.load(open(os.environ["RELEASE_JSON"], encoding="utf-8"))
    else:
        raw = subprocess.run(["gh", "api", f"repos/{os.environ['REPO']}/releases/tags/{tag}"],
                             check=True, capture_output=True, text=True).stdout
        rel = json.loads(raw)
    text = build_text(tag, rel.get("name") or tag, rel.get("body") or "", rel["html_url"])
    for part in tg_post.split(text):
        print("message_id:", tg_post.call("sendMessage", {"chat_id": tg_post.CHAT, "parse_mode": "HTML", "text": part,
                                                          "disable_notification": tg_post.SILENT,
                                                          "disable_web_page_preview": True}).get("message_id"))
    if tag.startswith("win-v"):
        return  # установщик Windows больше 50 МБ: в канале только ссылка
    apks = [a for a in rel.get("assets", []) if a["name"].endswith(".apk")]
    if not apks:
        print("APK в релизе нет, файл не отправляю")
        return
    apk = apks[0]
    if apk["size"] > MAX_FILE:
        print("APK больше 50 МБ, в канале только ссылка")
        return
    os.makedirs("/tmp/tgdoc", exist_ok=True)
    path = os.path.join("/tmp/tgdoc", apk["name"])
    fetch(apk["browser_download_url"], path)
    sums = [a for a in rel["assets"] if a["name"] == apk["name"] + ".sha256"]
    if sums:
        fetch(sums[0]["browser_download_url"], path + ".sha256")
        want = open(path + ".sha256").read().split()[0].lower()
        got = hashlib.sha256(open(path, "rb").read()).hexdigest()
        if want != got:
            sys.exit("SHA-256 файла не совпадает с .sha256: в канал не отправляю")
    print("message_id:", tg_post.call("sendDocument", {"chat_id": tg_post.CHAT, "disable_notification": str(tg_post.SILENT).lower()},
                                      {"document": path}).get("message_id"))


if __name__ == "__main__":
    main()
