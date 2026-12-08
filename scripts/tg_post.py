#!/usr/bin/env python3
"""Публикация поста в Telegram-канал через Bot API.

Переменные окружения: TELEGRAM_BOT_TOKEN, TELEGRAM_CHAT_ID (@канал или числовой id).
Необязательно: TG_API (адрес API, для тестов), TG_SILENT=1 (без звука).
Использование: tg_post.py --file docs/posts/x.md [--text "..."] [--images a.png,b.png]
Правка уже опубликованного текстового поста: tg_post.py --file x.md --edit <номер сообщения> (номер печатается при публикации
и виден в ссылке на пост: t.me/NetDecks/<номер>). Удаление: tg_post.py --delete <номер>.
Файл (до 50 МБ): tg_post.py --document NetDeck.apk --text "подпись до 1024 знаков".
Текст в формате Telegram-HTML: <b>, <i>, <a href>, <code>, <pre>. Остальные < и & надо экранировать.
"""
import argparse, json, mimetypes, os, sys, urllib.request, uuid

API = os.environ.get("TG_API", "https://api.telegram.org")
TOKEN = os.environ.get("TELEGRAM_BOT_TOKEN", "")
CHAT = os.environ.get("TELEGRAM_CHAT_ID", "")
SILENT = os.environ.get("TG_SILENT") == "1"
CAPTION_MAX, TEXT_MAX = 1024, 4096


def call(method, fields, files=None):
    url = f"{API}/bot{TOKEN}/{method}"
    if files:
        boundary = uuid.uuid4().hex
        body = b""
        for k, v in fields.items():
            body += f'--{boundary}\r\nContent-Disposition: form-data; name="{k}"\r\n\r\n{v}\r\n'.encode()
        for name, path in files.items():
            ctype = mimetypes.guess_type(path)[0] or "application/octet-stream"
            body += (f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"; filename="{os.path.basename(path)}"\r\n'
                     f'Content-Type: {ctype}\r\n\r\n').encode() + open(path, "rb").read() + b"\r\n"
        body += f"--{boundary}--\r\n".encode()
        req = urllib.request.Request(url, body, {"Content-Type": f"multipart/form-data; boundary={boundary}"})
    else:
        req = urllib.request.Request(url, json.dumps(fields).encode(), {"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            data = json.load(r)
    except urllib.error.HTTPError as e:  # Telegram отвечает JSON с описанием ошибки
        data = json.load(e)
    if not data.get("ok"):
        # токен в сообщение не попадает
        sys.exit(f"Telegram {method}: {data.get('error_code')} {data.get('description')}")
    return data["result"]


def split(text):
    parts = []
    while len(text) > TEXT_MAX:
        cut = text.rfind("\n\n", 0, TEXT_MAX)
        cut = cut if cut > 0 else text.rfind("\n", 0, TEXT_MAX)
        cut = cut if cut > 0 else TEXT_MAX
        parts.append(text[:cut].rstrip())
        text = text[cut:].lstrip()
    return parts + [text] if text else parts


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--file")
    ap.add_argument("--text", default="")
    ap.add_argument("--images", default="")
    ap.add_argument("--edit", type=int, default=0)
    ap.add_argument("--delete", type=int, default=0)
    ap.add_argument("--document", default="")
    a = ap.parse_args()
    if not TOKEN or not CHAT:
        sys.exit("Нет секретов TELEGRAM_BOT_TOKEN / TELEGRAM_CHAT_ID")
    if a.delete:
        call("deleteMessage", {"chat_id": CHAT, "message_id": a.delete})
        print(f"Удалено сообщение {a.delete}")
        return
    text = a.text
    if a.file:
        text = open(a.file, encoding="utf-8").read()
    text = text.strip()
    if a.document:
        if not os.path.isfile(a.document):
            sys.exit(f"Нет файла: {a.document}")
        if os.path.getsize(a.document) > 50 * 1024 * 1024:
            sys.exit("Файл больше 50 МБ: Telegram не примет")
        if len(text) > CAPTION_MAX:
            sys.exit("Подпись к файлу не длиннее 1024 знаков")
        f = {"chat_id": CHAT, "parse_mode": "HTML", "disable_notification": str(SILENT).lower()}
        if text:
            f["caption"] = text
        print("message_id:", call("sendDocument", f, {"document": a.document}).get("message_id"))
        return
    images = [p.strip() for p in a.images.split(",") if p.strip()]
    if not text and not images:
        sys.exit("Пустой пост")
    for p in images:
        if not os.path.isfile(p):
            sys.exit(f"Нет файла: {p}")
    if a.edit:
        if images:
            sys.exit("Правка поддерживает только текст")
        if len(text) > TEXT_MAX:
            sys.exit("Для правки текст не длиннее 4096 знаков")
        call("editMessageText", {"chat_id": CHAT, "message_id": a.edit, "parse_mode": "HTML", "text": text})
        print(f"Отредактировано сообщение {a.edit}")
        return
    base = {"chat_id": CHAT, "parse_mode": "HTML", "disable_notification": SILENT}
    rest = text
    if images:
        caption = text if len(text) <= CAPTION_MAX else ""
        rest = "" if caption else text
        if len(images) == 1:
            f = {"chat_id": CHAT, "parse_mode": "HTML", "disable_notification": str(SILENT).lower()}
            if caption:
                f["caption"] = caption
            print("message_id:", call("sendPhoto", f, {"photo": images[0]}).get("message_id"))
        else:
            media = [{"type": "photo", "media": f"attach://p{i}"} for i in range(len(images))]
            if caption:
                media[0].update(caption=caption, parse_mode="HTML")
            res = call("sendMediaGroup", {"chat_id": CHAT, "media": json.dumps(media),
                                          "disable_notification": str(SILENT).lower()},
                       {f"p{i}": p for i, p in enumerate(images)})
            print("message_id:", ",".join(str(m.get("message_id")) for m in res) if isinstance(res, list) else "")
    for part in split(rest):
        print("message_id:", call("sendMessage", {**base, "text": part, "disable_web_page_preview": False}).get("message_id"))
    print("Опубликовано")


if __name__ == "__main__":
    main()
