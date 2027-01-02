"""Windows, Python 3, Android Studio JBR 21. Outputs a local debug APK."""
import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import zipfile

src = Path(__file__).resolve().parent
work = src.parent / "build" / "phone"
work.mkdir(parents=True, exist_ok=True)
os.chdir(work)
java = Path(os.environ.get("JAVA_HOME", r"C:\Program Files\Android\Android Studio\jbr")) / "bin"
tools = work / "android-16"
sdk = work / "android-36" / "android.jar"

def run(*args):
    subprocess.run(list(map(str, args)), check=True)

def fetch(name, url, checksum):
    path = Path(name)
    if not path.exists():
        run("curl.exe", "-fsSL", "--retry", 2, "-o", path, url)
    digest = hashlib.new("sha256" if len(checksum) == 64 else "sha1", path.read_bytes())
    if digest.hexdigest() != checksum:
        raise ValueError("Checksum inválido: " + name)
    return zipfile.ZipFile(path)

base = "https://dl.google.com/android/repository/"
for name, sha, target in [
    ("build-tools_r36_windows.zip", "f16ccffd34de8790dede813a6c7d8e2c11a27b50", tools / "aapt2.exe"),
    ("platform-36_r02.zip", "2c1a80dd4d9f7d0e6dd336ec603d9b5c55a6f576", sdk)
]:
    if not target.exists():
        with fetch(name, base + name, sha) as z:
            z.extractall()

url = "https://repo.maven.apache.org/maven2/dev/g000sha256/tdl-coroutines-android/20.0.0/tdl-coroutines-android-20.0.0.aar"
with fetch("tdl.aar", url, "6a8bd4a9c90e800506367d7c7b2cb2115df12b45213a7bd4f0f0296c24f84de2") as aar, tempfile.TemporaryDirectory(dir=work) as tmp:
    out = Path(tmp)
    smoke = "--smoke" in sys.argv
    sources = sorted((src/"src").glob("*.java"))
    manifest = src/"AndroidManifest.xml"
    if smoke:
        sources.remove(src/"src"/"JsonClient.java")
        sources.append(src/"test"/"JsonClient.java")
        sources.remove(src/"src"/"Main.java")
        main = (src/"src"/"Main.java").read_text(encoding="utf8")
        main = main.replace("view.setAdapter(adapter);", """view.setAdapter(adapter);
        adapter.registerDataSetObserver(new android.database.DataSetObserver() {
            public void onChanged() {
                long start = dev.g000sha256.tdl.internal.JsonClient.started;
                if (start != 0) android.util.Log.i("ReaderFixture","rows="+adapter.getCount()+" ms="+(android.os.SystemClock.elapsedRealtime()-start));
            }
        });
        if (adapter.getCount()>0 && dev.g000sha256.tdl.internal.JsonClient.started!=0)
            android.util.Log.i("ReaderFixture","rows="+adapter.getCount()+" ms="+(android.os.SystemClock.elapsedRealtime()-dev.g000sha256.tdl.internal.JsonClient.started));""")
        (out/"Main.java").write_text(main.replace("super.onCreate(state);",
            "super.onCreate(state); dev.g000sha256.tdl.internal.JsonClient.prepare(this);"), encoding="utf8")
        sources.append(out/"Main.java")
        content = manifest.read_text().replace('package="local.mangadl.reader"', 'package="local.mangadl.smoke"')
        content = content.replace('local.mangadl.reader.updates','local.mangadl.smoke.updates')
        manifest = out/"AndroidManifest.xml"
        manifest.write_text(content.replace('android:name=".Main"', 'android:name="local.mangadl.reader.Main"'))
    run(java/"javac", "-encoding", "UTF-8", "--release", 8, "-cp", sdk,
        "-d", out, *sources)
    run(java/"java", "-cp", tools/"lib/d8.jar", "com.android.tools.r8.D8", "--min-api", 26,
        "--lib", sdk, "--output", out, *out.rglob("*.class"))
    unsigned = out/"unsigned.apk"
    run(tools/"aapt2.exe", "link", "-I", sdk, "--manifest", manifest, "-o", unsigned)
    with zipfile.ZipFile(unsigned, "a", zipfile.ZIP_DEFLATED) as apk:
        apk.write(out/"classes.dex", "classes.dex")
        for license_file in ("Apache-2.0.txt", "Boost-1.0.txt", "NOTICE.txt"):
            apk.write(src/license_file, "assets/licenses/"+license_file)
        if smoke:
            apk.write("fixture.cbz","assets/fixture.cbz")
        for name in ([] if smoke else aar.namelist()):
            if name.endswith(".so"):
                apk.writestr("lib/" + name[4:], aar.read(name))
    run(tools/"zipalign.exe", "-f", 4, unsigned, out/"aligned.apk")
    # Keep the original signing identity across Gradle clean and fresh checkouts.
    key = Path.home()/".android"/"manga-dl"/"reader-debug.keystore"
    key.parent.mkdir(parents=True, exist_ok=True)
    legacy = work/"reader-debug.keystore"
    if legacy.exists():
        if not key.exists():
            with key.open("xb") as output:
                output.write(legacy.read_bytes())
        if key.read_bytes() != legacy.read_bytes():
            raise RuntimeError("Chaves de assinatura divergentes. Verifique o backup antes de compilar.")
    if not key.exists():
        if (work/"MangaDL.apk").exists():
            raise RuntimeError("Restaure a chave original do APK antes de atualizar.")
        run(java/"keytool", "-genkeypair", "-keystore", key, "-storepass", "android",
            "-alias", "debug", "-keyalg", "RSA", "-validity", 3650, "-dname", "CN=Android Debug")
    signer = [java/"java", "-jar", tools/"lib/apksigner.jar"]
    target = work/("Smoke.apk" if smoke else "MangaDL.apk")
    run(*signer, "sign", "--ks", key, "--ks-pass", "pass:android", "--out", target, out/"aligned.apk")
    run(*signer, "verify", "--verbose", target)
    run(tools/"aapt2.exe", "dump", "badging", target)
    print(target)
