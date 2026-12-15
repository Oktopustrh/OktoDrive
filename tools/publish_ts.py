import hashlib, json, os, re, subprocess, tempfile
from pathlib import Path

apk, = Path("app/build/outputs/apk/release").glob("*.apk")
sdk = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0"
badging = subprocess.check_output([str(sdk/"aapt"),"dump","badging",str(apk)],text=True)
p = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'",badging)
minimum = re.search(r"sdkVersion:'(\d+)'",badging)
assert p and minimum and p[1]=="no.oktodrive.ts", "Unexpected application ID"
assert "application-debuggable" not in badging, "Only a release APK may be published"
assert not os.environ.get("OKTODRIVE_TS_TEST_PASSWORD"), "Private password must not be embedded"
cert = subprocess.check_output([str(sdk/"apksigner"),"verify","--print-certs",str(apk)],text=True)
signers = re.findall(r"Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]+)",cert)
assert len(signers)==1
expected_signer = "f99f16ec50a70a54368ad0a3318fcbbf2dfbfd158f8e8dcbab8896f409c68186"
if signers[0].lower() != expected_signer:
    raise RuntimeError("APK does not use the permanent OktoDrive TS release certificate")
repo = os.environ["GITHUB_REPOSITORY"]
tag = "ts-"+p[3]
assert re.fullmatch(r"ts-[0-9.]+",tag)
name = "OktoDrive-TS-"+p[3]+".apk"
history = json.loads(Path("app/src/main/assets/pilot-releases.json").read_text())
current = [x for x in history if x["versionCode"] == int(p[2]) and x["versionName"] == p[3]]
assert len(current) == 1 and current[0]["notes"].strip(), "Missing release notes for this build"
notes = current[0]["notes"].strip()
assert len(notes) <= 1200, "Pilot release notes must be concise"
history = sorted([x for x in history if x["versionCode"] <= int(p[2])], key=lambda x: x["versionCode"], reverse=True)[:12]
metadata = dict(applicationId=p[1],versionCode=int(p[2]),versionName=p[3],minSdk=int(minimum[1]),certificateSha256=signers[0].lower(),sha256=hashlib.sha256(apk.read_bytes()).hexdigest(),downloadUrl=f"https://github.com/{repo}/releases/download/{tag}/{name}",sourceCommit=os.environ["GITHUB_SHA"],releaseNotes=notes,releaseHistory=history)
def gh(*args,check=True):
    return subprocess.run(["gh",*args],check=check,capture_output=True,text=True)
with tempfile.TemporaryDirectory() as d:
    root=Path(d)
    releases = json.loads(gh("release","list","--limit","100","--json","tagName,isDraft","--repo",repo).stdout)
    current_version = tuple(int(x) for x in p[3].split("."))
    for release in releases:
        match = re.fullmatch(r"ts-(\d+)\.(\d+)\.(\d+)", release["tagName"])
        if match and not release["isDraft"] and tuple(map(int, match.groups())) > current_version:
            raise RuntimeError("A newer pilot release already exists: "+release["tagName"])
    prior=gh("release","view","ts-latest","--repo",repo,check=False)
    if prior.returncode==0:
        gh("release","download","ts-latest","--pattern","update-ts.json","--dir",d,"--repo",repo)
        old=json.loads((root/"update-ts.json").read_text())
        assert old["applicationId"]==metadata["applicationId"]
        assert old["certificateSha256"]==metadata["certificateSha256"],"Signing key changed"
        if old["versionCode"]>=metadata["versionCode"]:
            print("No newer versionCode; leaving published release intact")
            raise SystemExit(0)
    elif "release not found" not in prior.stderr.lower():
        raise RuntimeError("Could not verify previous release: "+prior.stderr)
    (root/"update-ts.json").write_text(json.dumps(metadata,indent=2))
    (root/name).write_bytes(apk.read_bytes())
    checksum = root/(name+".sha256")
    checksum.write_text(metadata["sha256"]+"  "+name+"\n")
    if gh("release","view",tag,"--repo",repo,check=False).returncode!=0:
        gh("release","create",tag,str(root/name),str(root/"update-ts.json"),str(checksum),"--target",os.environ["GITHUB_SHA"],"--title","OktoDrive TS "+p[3],"--notes",notes,"--latest=false","--repo",repo)
    else:
        raise RuntimeError("Version release already exists; increase versionCode")
    # Verify the actual public versioned APK before advertising it in the channel.
    verified = root/"verified"
    verified.mkdir()
    gh("release","download",tag,"--pattern",name,"--dir",str(verified),"--repo",repo)
    assert hashlib.sha256((verified/name).read_bytes()).hexdigest()==metadata["sha256"], "Published APK differs"
    if prior.returncode!=0:
        gh("release","create","ts-latest",str(root/"update-ts.json"),"--target",os.environ["GITHUB_SHA"],"--title","OktoDrive TS update channel","--notes","Manifest points to a versioned APK.","--latest=false","--repo",repo)
    else:
        gh("release","upload","ts-latest",str(root/"update-ts.json"),"--clobber","--repo",repo)
    channel = root/"channel"
    channel.mkdir()
    gh("release","download","ts-latest","--pattern","update-ts.json","--dir",str(channel),"--repo",repo)
    assert json.loads((channel/"update-ts.json").read_text())==metadata, "Update channel verification failed"
    print("Published",metadata["versionName"])
