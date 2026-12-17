"""Fail-closed checks for the OktoDrive TS Pilot updater."""
import os
import re
import subprocess

REPO = "Oktopustrh/OktoDrive"
TRUSTED_BASE = "7b655c0a8a2cc99ea1f35d4ef37e4026b5c70d52"
APP_ID = "no.oktodrive.ts"
BASE_VERSION = (0, 3, 45)
BASE_BUILD = 1075


def version_tuple(version):
    if not isinstance(version, str) or not re.fullmatch(r"\d+\.\d+\.\d+", version):
        raise RuntimeError("Invalid Pilot version")
    return tuple(map(int, version.split(".")))


def expected_version(env):
    if env.get("GITHUB_REPOSITORY", "").casefold() != REPO.casefold():
        raise RuntimeError("Wrong Pilot repository")
    if env.get("GITHUB_EVENT_NAME") != "push":
        raise RuntimeError("Pilot releases must be published by the push workflow")
    match = re.fullmatch(r"refs/heads/test/ts-(\d+\.\d+\.\d+)", env.get("GITHUB_REF", ""))
    if not match or version_tuple(match[1]) <= BASE_VERSION:
        raise RuntimeError("Wrong Pilot release branch")
    return match[1]


def verify_source(env=os.environ):
    expected = expected_version(env)
    head = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    if head != env.get("GITHUB_SHA"):
        raise RuntimeError("Release checkout differs from the triggering commit")
    subprocess.run(["git", "merge-base", "--is-ancestor", TRUSTED_BASE, head], check=True)
    return expected


def check_apk(expected, app_id, version, build, min_sdk, debuggable):
    if app_id != APP_ID or debuggable or min_sdk != 24:
        raise RuntimeError("Expected a non-debug no.oktodrive.ts APK with minSdk 24")
    if version != expected or type(build) is not int or build <= BASE_BUILD:
        raise RuntimeError("Pilot APK version does not match the branch or build number did not increase")


def check_previous(old, new):
    if old.get("applicationId") != APP_ID or old.get("certificateSha256") != new["certificateSha256"]:
        raise RuntimeError("Previous Pilot application or signer does not match")
    old_code = old.get("versionCode")
    if type(old_code) is not int:
        raise RuntimeError("Previous Pilot build number is invalid")
    old_version = version_tuple(old.get("versionName"))
    new_version = version_tuple(new["versionName"])
    if old_code >= new["versionCode"] or old_version >= new_version:
        raise RuntimeError("Refusing to replace the Pilot feed with the same or an older release")


if __name__ == "__main__":
    print("Verified Pilot source for", verify_source())
