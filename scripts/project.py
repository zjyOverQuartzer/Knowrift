"""Windows developer entry points. Changes to the environment stay in this process."""

import argparse
from datetime import datetime
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import venv
import winreg
from zipfile import ZipFile

from dependencies import write_inventory
from verify_core import jar_probe, verify_frozen_files, verify_initialization_schema

ROOT = Path(__file__).resolve().parents[1]
DESKTOP = ROOT / "desktop"
RUST = DESKTOP / "src-tauri"
WORKERS = ROOT / "workers"
JAR = ROOT / "backend/target/knowrift-core.jar"
EXE = RUST / "target/release/knowrift.exe"
PYTHON = WORKERS / ".venv/Scripts/python.exe"
PROGRAMS = Path(os.environ["ProgramFiles(x86)"])
OUTPUT = ROOT / "artifacts/M0-02"
MAVEN = ("mvn.cmd", "-B", "-ntp", "-f", "backend/pom.xml")
LOCAL_CONFIGS = {"application-local.yml", "application-local.yaml", "application-local.properties"}


def sha256(path):
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def command(*args, cwd=ROOT, expected=0, quiet=False):
    """Use explicit executables. A nonzero exit is fatal unless it is an expected refusal."""
    executable = shutil.which(args[0])
    require(executable, f"Missing tool: {args[0]}")
    print(f"\n[{cwd.relative_to(ROOT)}] {subprocess.list2cmdline(args)}", flush=True)
    result = subprocess.run(
        [executable, *args[1:]], cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        text=True, encoding="utf-8", errors="replace",
    )
    if not quiet or result.returncode != expected:
        print(result.stdout, end="")
    print(f"exit={result.returncode} expected={expected}", flush=True)
    require(result.returncode == expected, f"{args[0]} failed")
    return result.stdout


def select_jdk(requested):
    candidates = [requested] if requested else [os.getenv("JAVA_HOME"), r"D:\java\jdk-17"]
    for item in filter(None, candidates):
        home = Path(item)
        release = home / "release"
        if (home / "bin/javac.exe").is_file() and release.is_file() and re.search(
            r'^JAVA_VERSION="17[."]', release.read_text(encoding="utf-8"), re.MULTILINE
        ):
            return home.resolve()
    raise RuntimeError("JDK 17 required. Set KNOWRIFT_JAVA_HOME or supply -JavaHome.")


def windows_tools():
    vswhere = PROGRAMS / "Microsoft Visual Studio/Installer/vswhere.exe"
    require(vswhere.is_file(), "Install Microsoft C++ Build Tools")
    location = command(
        str(vswhere), "-utf8", "-latest", "-products", "*", "-requires",
        "Microsoft.VisualStudio.Component.VC.Tools.x86.x64", "-property", "installationPath",
    ).strip()
    require(location, "Install MSVC x64 tools")
    vc = Path(location) / "VC/Tools/MSVC"
    compilers = sorted(vc.glob("*/bin/Hostx64/x64/cl.exe"))
    require(compilers, "Missing x64 compiler")
    compiler = compilers[-1]
    require(compiler.with_name("link.exe").exists(), "Missing MSVC linker")
    print("MSVC:", compiler)
    roots = {PROGRAMS / "Windows Kits/10"}
    for view in [winreg.KEY_WOW64_32KEY, winreg.KEY_WOW64_64KEY]:
        try:
            with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r"SOFTWARE\Microsoft\Windows Kits\Installed Roots",
                                0, winreg.KEY_READ | view) as key:
                roots.add(Path(winreg.QueryValueEx(key, "KitsRoot10")[0]))
        except FileNotFoundError:
            continue
    versions = [p.name for kits in roots for p in (kits / "Lib").glob("10.*")
                if (p / "um/x64/kernel32.lib").is_file() and (kits / "bin" / p.name / "x64/rc.exe").is_file()]
    require(versions, "Install Windows SDK with x64 libraries and resource compiler")
    print("Windows SDK:", sorted(versions))
    for base in [PROGRAMS, Path(os.environ["LOCALAPPDATA"])]:
        runtimes = list((base / "Microsoft/EdgeWebView/Application").glob("*/msedgewebview2.exe"))
        if runtimes:
            print("WebView2:", [p.parent.name for p in runtimes])
            return
    raise RuntimeError("Microsoft Edge WebView2 runtime missing")


def doctor(java_home):
    require(sys.version_info[:2] == (3, 12), "Python 3.12 required")
    print("Windows:", sys.getwindowsversion().build, os.environ["PROCESSOR_ARCHITECTURE"])
    print("Python:", sys.version, sys.executable)
    jdk = select_jdk(java_home)
    cargo = Path(os.environ.get("CARGO_HOME", Path.home() / ".cargo")) / "bin"
    os.environ["JAVA_HOME"] = str(jdk)
    os.environ["PATH"] = os.pathsep.join([str(jdk / "bin"), str(cargo), os.environ["PATH"]])
    os.environ["MAVEN_OPTS"] = os.getenv("MAVEN_OPTS", "") + " -Dfile.encoding=UTF-8"
    os.environ.setdefault("CARGO_BUILD_JOBS", "4")
    os.environ.pop("CARGO_TARGET_DIR", None)
    os.environ["CARGO_TERM_COLOR"] = "never"
    print("JDK:", jdk)
    command("java.exe", "-version")
    require("Java version: 17." in command("mvn.cmd", "-version"), "Maven must use Java 17")
    require(command("node.exe", "-v").startswith("v24."), "Node.js 24 required")
    command("npm.cmd", "-v", cwd=DESKTOP)
    windows_tools()
    rust = command("rustc.exe", "-Vv", cwd=RUST)
    require("host: x86_64-pc-windows-msvc" in rust, "Select the x64 MSVC Rust toolchain")
    command("cargo.exe", "-V", cwd=RUST)
    command("rustfmt.exe", "-V", cwd=RUST)
    command("cargo.exe", "clippy", "-V", cwd=RUST)


def record_inputs(run):
    if (ROOT / ".git").exists() and shutil.which("git.exe"):
        command("git.exe", "--no-optional-locks", "rev-parse", "HEAD")
        print("Working tree inputs, including local changes. See inputs.sha256.")
    else:
        print("Source copy without Git history. See inputs.sha256.")
    patterns = (
        ".editorconfig", ".gitignore", ".gitattributes", "scripts/*.ps1", "scripts/*.py", "scripts/fixtures/*.java",
        "backend/pom.xml", "backend/application-local.example.yml", "backend/src/**/*",
        "desktop/.npmrc", "desktop/*.json", "desktop/*.ts", "desktop/index.html",
        "desktop/src/**/*", "desktop/tests/**/*", "desktop/src-tauri/*.toml",
        "desktop/src-tauri/Cargo.lock", "desktop/src-tauri/build.rs", "desktop/src-tauri/*.json",
        "desktop/src-tauri/capabilities/*.json", "desktop/src-tauri/icons/*", "desktop/src-tauri/src/**/*.rs",
        "workers/pyproject.toml", "workers/knowrift_worker/**/*.py", "workers/tests/**/*.py",
    )
    files = {p for pattern in patterns for p in ROOT.glob(pattern)
             if p.is_file() and p.name.lower() not in LOCAL_CONFIGS}
    manifest = run / "inputs.sha256"
    with manifest.open("x", encoding="utf-8", newline="\n") as stream:
        for path in sorted(files):
            stream.write(f"{sha256(path)}  {path.relative_to(ROOT).as_posix()}\n")
    print(f"Input manifest SHA256 {sha256(manifest)} files={len(files)}")


def inventory(run):
    listing = run / "maven-list.txt"
    command(*MAVEN, "org.apache.maven.plugins:maven-dependency-plugin:3.10.0:list",
            "-DoutputAbsoluteArtifactFilename=true", f"-DoutputFile={listing}")
    metadata = command("cargo.exe", "metadata", "--format-version=1", "--locked", "--offline",
                       "--filter-platform", "x86_64-pc-windows-msvc", cwd=RUST, quiet=True)
    write_inventory(run / "dependencies.csv", DESKTOP, listing.read_text(encoding="utf-8"), metadata)


def check_packaging(run):
    """Check the real archive and exercise Maven exclusions without touching user settings."""
    with ZipFile(JAR) as jar:
        require("BOOT-INF/classes/application.yml" in jar.namelist(), "Missing default configuration")
        require(not any(Path(name).name.lower() in LOCAL_CONFIGS for name in jar.namelist()),
                "Local configuration found in JAR")

    # Exercise the same POM offline with synthetic files, even on a clean checkout.
    with tempfile.TemporaryDirectory(dir=run) as tmp:
        root = Path(tmp)
        shutil.copyfile(ROOT / "backend/pom.xml", root / "pom.xml")
        resources = root / "src/main/resources"
        (resources / "config").mkdir(parents=True)
        (resources / "application.yml").write_text("probe: public\n", encoding="utf-8")
        for folder in (resources, resources / "config"):
            for name in LOCAL_CONFIGS:
                (folder / name).write_text("probe=local\n", encoding="utf-8")
        command("mvn.cmd", "-B", "-ntp", "-o", "process-resources", cwd=root)
        classes = root / "target/classes"
        outputs = {p.relative_to(classes).as_posix() for p in classes.rglob("*") if p.is_file()}
        require(outputs == {"application.yml"}, "Maven resource exclusions failed")
    print("PASS packaging: default present, local configuration excluded")


def check(build, run):
    record_inputs(run)
    command(*MAVEN, "clean", "verify")
    check_packaging(run)
    status = command("java.exe", "-jar", str(JAR), "--self-check")
    require("KNOWRIFT_SELF_CHECK_OK mode=simulated" in status, "JAR did not confirm simulation")
    command("java.exe", "-jar", str(JAR), "--unsupported", expected=2)
    verify_frozen_files()
    verify_initialization_schema()
    jar_probe(run)
    if not PYTHON.exists():
        venv.create(WORKERS / ".venv", with_pip=False)
    python = (str(PYTHON), "-B", "-X", "utf8")
    require("Python 3.12." in command(*python, "-V"), "Wrong worker venv")
    command(*python, "-m", "unittest", "discover", "-s", "tests", "-v", cwd=WORKERS)
    command(*python, "-m", "knowrift_worker", "--self-check", cwd=WORKERS)
    command("npm.cmd", "ci", "--prefer-offline", cwd=DESKTOP)
    command("npm.cmd", "test", cwd=DESKTOP)
    command("cargo.exe", "fmt", "--", "--check", cwd=RUST)
    command("cargo.exe", "clippy", "--locked", "--all-targets", "--", "-D", "warnings", cwd=RUST)
    classpath_file = run / "fixture-classpath.txt"
    command(*MAVEN, "org.apache.maven.plugins:maven-dependency-plugin:3.10.0:build-classpath",
            f"-Dmdep.outputFile={classpath_file}")
    os.environ["KNOWRIFT_TEST_CORE_CLASSPATH"] = os.pathsep.join((
        str(ROOT / "backend/target/test-classes"), str(ROOT / "backend/target/classes"),
        classpath_file.read_text(encoding="utf-8").strip(),
    ))
    try:
        command("cargo.exe", "test", "--locked", cwd=RUST)
    finally:
        os.environ.pop("KNOWRIFT_TEST_CORE_CLASSPATH", None)
    if build:
        # Tauri runs the same npm build through beforeBuildCommand.
        command("npm.cmd", "run", "tauri", "--", "build", "--ci", "--no-bundle", "--", "--locked",
                cwd=DESKTOP)
        inventory(run)
        java = Path(os.environ["JAVA_HOME"]) / "bin/java.exe"
        for directory in [EXE.parent, run]:
            shutil.copyfile(JAR, directory / JAR.name)
            (directory / "dev-java.txt").write_text(str(java) + "\n", encoding="utf-8")
        shutil.copyfile(EXE, run / EXE.name)
    else:
        command("npm.cmd", "run", "build", cwd=DESKTOP)
    for path in ([JAR, EXE] if build else [JAR]):
        print(f"SHA256 {sha256(path)} {path.relative_to(ROOT)} bytes={path.stat().st_size}")


class Log:
    def __init__(self, file):
        self.file = file

    def write(self, text):
        sys.__stdout__.write(text)
        self.file.write(text)

    def flush(self):
        sys.__stdout__.flush()
        self.file.flush()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("doctor", "check", "build"))
    parser.add_argument("--java-home")
    args = parser.parse_args()
    run = OUTPUT / datetime.now().strftime("%Y%m%d-%H%M%S-%f")
    run.mkdir(parents=True)
    print("Evidence:", run)
    with (run / "run.log").open("x", encoding="utf-8") as log:
        sys.stdout = Log(log)
        try:
            print(f"runId={run.name} action={args.action} root={ROOT}")
            doctor(args.java_home)
            if args.action != "doctor":
                check(args.action == "build", run)
            print("PASS", args.action, datetime.now().astimezone().isoformat())
            return 0
        except (OSError, RuntimeError, ValueError) as error:
            print("FAIL", str(error))
            return 1
        finally:
            sys.stdout = sys.__stdout__


if __name__ == "__main__":
    sys.exit(main())
