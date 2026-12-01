#!/usr/bin/env python3
"""Fills in ASCII Cam's Play Console listing and uploads the release bundle, in one edit.

    ~/.cache/hip-play-venv/bin/python upload_to_play.py            # dry run: does it all, then discards
    ~/.cache/hip-play-venv/bin/python upload_to_play.py --commit   # keeps it
    add --no-bundle to update only the listing and graphics (a versionCode can be uploaded once)

Needs: the app created in Play Console (the API can't create apps), the service account given
access to it, and app/build/outputs/bundle/release/app-release.aab (../release.sh).

What it sets: en-US name, short and full description (listing-en.txt), app icon, feature graphic,
phone screenshots (screenshots/*.png, in name order), contact email, and the bundle as a
*draft* release on closed testing (track `alpha`; never internal). Nothing goes to users: a draft must still be rolled out by hand.
"""
import glob, os, sys
from google.oauth2 import service_account
from google.auth.transport.requests import AuthorizedSession

PACKAGE = "com.asciicam.myapp"
# Closed testing. Never the internal track (owner's rule).
TRACK = os.environ.get("PLAY_TRACK", "alpha")
LANG = "en-US"
CONTACT_EMAIL = "dumpsterfirestudio.art@gmail.com"
HERE = os.path.dirname(os.path.abspath(__file__))
AAB = os.path.join(HERE, "..", "app", "build", "outputs", "bundle", "release", "app-release.aab")
KEY = os.path.expanduser("~/Downloads/I Parked Here/play-api-key.json")
BASE = f"https://androidpublisher.googleapis.com/androidpublisher/v3/applications/{PACKAGE}"
UPLOAD = f"https://androidpublisher.googleapis.com/upload/androidpublisher/v3/applications/{PACKAGE}"


def listing_texts():
    parts = open(os.path.join(HERE, "listing-en.txt"), encoding="utf-8").read().split("=== ")[1:]
    texts = {}
    for p in parts:
        name, body = p.split(" ===\n", 1)
        texts[name.split(" (")[0]] = body.strip()
    return texts["App name"], texts["Short description"], texts["Full description"]


def check(r, what):
    if not r.ok:
        sys.exit(f"{what}: HTTP {r.status_code}\n{r.text[:800]}")
    return r.json() if r.content else {}


def main():
    commit = "--commit" in sys.argv
    api = AuthorizedSession(service_account.Credentials.from_service_account_file(
        KEY, scopes=["https://www.googleapis.com/auth/androidpublisher"]))
    edit = check(api.post(f"{BASE}/edits"), "create edit")["id"]
    E = f"{BASE}/edits/{edit}"
    done = False
    try:
        title, short, full = listing_texts()
        check(api.put(f"{E}/listings/{LANG}", json={
            "language": LANG, "title": title, "shortDescription": short, "fullDescription": full}), "listing")
        print("listing: ok")
        check(api.patch(f"{E}/details", json={"defaultLanguage": LANG, "contactEmail": CONTACT_EMAIL}), "details")
        print("details: ok")

        def upload_image(kind, path):
            with open(path, "rb") as f:
                check(api.post(f"{UPLOAD}/edits/{edit}/listings/{LANG}/{kind}?uploadType=media",
                               data=f.read(), headers={"Content-Type": "image/png"}), f"{kind} {path}")

        for kind, name in (("icon", "icon-512.png"), ("featureGraphic", "feature-graphic.png")):
            check(api.delete(f"{E}/listings/{LANG}/{kind}"), f"clear {kind}")
            upload_image(kind, os.path.join(HERE, name))
            print(f"{kind}: ok")
        shots = sorted(glob.glob(os.path.join(HERE, "screenshots", "*.png")))
        if shots:
            check(api.delete(f"{E}/listings/{LANG}/phoneScreenshots"), "clear screenshots")
            for s in shots:
                upload_image("phoneScreenshots", s)
            print(f"phoneScreenshots: {len(shots)} uploaded")
        else:
            print("phoneScreenshots: none in screenshots/ (Play needs at least 2)")

        if "--no-bundle" in sys.argv:
            print("bundle: skipped (--no-bundle)")
        elif os.path.exists(AAB):
            with open(AAB, "rb") as f:
                b = check(api.post(f"{UPLOAD}/edits/{edit}/bundles?uploadType=media", data=f.read(),
                                   headers={"Content-Type": "application/octet-stream"}), "bundle")
            vc = b["versionCode"]
            check(api.put(f"{E}/tracks/{TRACK}", json={"track": TRACK, "releases": [
                {"versionCodes": [str(vc)], "status": "draft", "name": f"{vc}"}]}), f"{TRACK} track")
            print(f"bundle: versionCode {vc}, draft on closed testing ({TRACK})")
        else:
            print("bundle: not built (run ../release.sh)")

        check(api.post(f"{E}:validate"), "validate")
        print("validate: ok")
        if commit:
            check(api.post(f"{E}:commit"), "commit")
            done = True
            print("COMMITTED")
        else:
            print("dry run: discarding the edit (use --commit to keep it)")
    finally:
        if not done:
            api.delete(E)


if __name__ == "__main__":
    main()
