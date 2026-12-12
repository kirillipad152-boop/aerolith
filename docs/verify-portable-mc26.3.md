# Experimental portable build for Minecraft 26.3

The **Verify experimental Aerolith portable JAR** Actions workflow tests the
exact pushed SHA on the experimental branch. It does not publish a release or
make changes to any branch. A final artifact is uploaded only after the Linux
and macOS GameTest jobs and all four exact-JAR JNI checks succeed.

1. In GitHub **Actions → Verify experimental Aerolith portable JAR**, open the
   successful run matching your experimental commit.
2. In **Artifacts**, download **aerolith-verified-portable-mc26.3**.
   Ignore the internal candidate and build inputs; they are not final.
3. Extract the artifact and copy its one JAR (not the ZIP) into `mods/`.
   Use Java 25 with Minecraft 26.3 / NeoForge 26.3.0.118 or newer. Back up
   the world before replacing a stable version. The SHA-256 sidecar can be
   checked with `shasum -a 256 -c aerolith-*-mc26.3.jar.sha256`.

The same JAR contains x86-64 Linux, x86-64 Windows, Apple Silicon macOS and Intel
macOS JNI libraries. Apple Silicon should use an arm64 Java installation. The
workflow tests each architecture on an actual hosted runner. Native-only
Windows verification does not exercise a Minecraft world; the included
Minecraft GameTest XML reports are from the Linux and two macOS runners.
This does not certify third-party modpacks or every server hardware profile.
