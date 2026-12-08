#!/usr/bin/env python3
"""Публикует выпуск в Telegram-канал одним постом: файл APK (Android) со списком изменений в подписи; для Windows сообщение со ссылкой.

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


def build_parts(tag, name, body, url):
    """Заголовок, основной текст и строка со ссылкой: из них собирается и сообщение, и подпись к файлу."""
    is_win = tag.startswith("win-v")
    ver = tag.split("v", 1)[1] if "v" in tag else tag
    if is_win:
        ver = re.sub(r"\s*\(.*\)$", "", ver)
        head = f"<b>NetDeck для Windows {html.escape(ver, quote=False)}</b>"
        body = windows_body(body)
    else:
        head = f"<b>NetDeck Mobile {html.escape(ver, quote=False)}</b>"
    link = f'<a href="{url}">Страница выпуска</a>'
    return head, md_to_html(body), (("⬇️ Скачать: " if is_win else "") + link)


def build_text(tag, name, body, url):
    head, main, link = build_parts(tag, name, body, url)
    return f"{head}\n\n{main}\n\n{link}"


def build_caption(head, main, link, limit=tg_post.CAPTION_MAX):
    """Подпись к файлу (у Telegram не больше 1024 знаков): если список изменений длиннее, строки с конца отбрасываются
    целиком (теги не рвутся), добавляется «…», ссылка на страницу выпуска остаётся."""
    def join(lines):
        return f"{head}\n\n" + "\n".join(lines) + f"\n\n{link}"
    lines = main.splitlines()
    if len(join(lines)) <= limit:
        return join(lines)
    while lines and len(join(lines + ["…"])) > limit:
        lines.pop()
        while lines and not lines[-1].strip():
            lines.pop()
    return join(lines + ["…"])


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
    head, main, link = build_parts(tag, rel.get("name") or tag, rel.get("body") or "", rel["html_url"])
    apks = [a for a in rel.get("assets", []) if a["name"].endswith(".apk")] if not tag.startswith("win-v") else []
    apk = apks[0] if apks and apks[0]["size"] <= MAX_FILE else None
    if apk is None:
        # файла нет или он больше 50 МБ (Windows): только сообщение со ссылкой
        for part in tg_post.split(f"{head}\n\n{main}\n\n{link}"):
            print("message_id:", tg_post.call("sendMessage", {"chat_id": tg_post.CHAT, "parse_mode": "HTML", "text": part,
                                                              "disable_notification": tg_post.SILENT,
                                                              "disable_web_page_preview": True}).get("message_id"))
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
    # один пост: файл APK, а список изменений в его подписи
    print("message_id:", tg_post.call("sendDocument", {"chat_id": tg_post.CHAT, "parse_mode": "HTML", "caption": build_caption(head, main, link),
                                                       "disable_notification": str(tg_post.SILENT).lower()},
                                      {"document": path}).get("message_id"))


if __name__ == "__main__":
    main()
