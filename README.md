<h1 align="center">SnowBall(SB)</h1>

<p align="center">A Minecraft Java Edition server built on Leaves and Paper.</p>

<p align="center">
  <img src="https://img.shields.io/badge/Minecraft-26.3-36584a?style=flat-square&amp;labelColor=282c28" alt="Minecraft 26.3">
  <img src="https://img.shields.io/badge/Java-25-99582f?style=flat-square&amp;labelColor=282c28" alt="Java 25">
</p>

<p align="center">
  <strong>English</strong> · <a href="README_cn.md">简体中文</a> · <a href="https://github.com/Yamada0001/SnowBall/releases">Releases</a> · <a href="docs/CONTRIBUTING.md">Contributing</a>
</p>

<p align="center">
  <img src="docs/snowball-cover.svg" width="840" alt="SnowBall winter cover: a snowman and a decorated Christmas tree. The demo rises from 5 to 20 TPS, changing from red through orange to green.">
  <br>
  <sub>Illustrative tick-rate animation · Not live telemetry or a benchmark.</sub>
</p>

SnowBall carries forward vanilla-mechanics fixes, fake players, and optional optimizations from [Leaves](https://github.com/LeavesMC/Leaves) and [Paper](https://github.com/PaperMC/Paper). The exact Paper source revision is pinned in [gradle.properties](gradle.properties).

## Build and run

Install JDK 25 and use the Gradle wrapper. Run these commands from the repository root:

```bash
./gradlew applyAllPatches
./gradlew :snowball-server:createLeavesclipJar --rerun
bash scripts/GetReleaseInfo.sh --artifact-path
```

On Windows, you can use `gradlew.bat` in place of `./gradlew`; run the last command in Git Bash or check `snowball-server/build/libs` directly. The runnable distribution is `SnowBall-{Minecraft version}-{Git short SHA}.jar`. For example, a build at commit `2c62d77` for Minecraft 26.3 is named `SnowBall-26.3-2c62d77.jar`. A build from an uncommitted working tree is stamped with the current HEAD, not a new commit.

Download published builds from this repository's Releases tab. Start the distribution with `java -jar SnowBall-26.3-2c62d77.jar --nogui`, substituting your actual file name.

Back up the server before upgrading. Existing settings remain in `config/leaves.yml` and `config/SnowBall.yml`; keep both files. The `/leaves` command remains available for compatibility. Older server jars that only accept the previous release asset name need a manual first upgrade to a SnowBall jar.

### Enable SIMD map color conversion (optional)

Use a JDK 25 distribution that includes `jdk.incubator.vector`. Put `--add-modules=jdk.incubator.vector` **before** `-jar` and substitute your actual jar name:

```bash
java --add-modules=jdk.incubator.vector -jar SnowBall-26.3-278-WorldTick.jar --nogui
```

`WARNING: Using incubator modules: jdk.incubator.vector` is expected. This accelerates bulk color matching in `MapPalette.imageToBytes` independently of world ticking. Omit the flag for scalar conversion. Plugin-provided color caches take precedence. Use `java --list-modules` to check module availability.

### Full active-world ticks (experimental, off by default)

**Upgrade note:** `active-worlds: true` now runs gameplay on world owners, not just preparation and cleanup. Turn it off before upgrading. Test plugins, transfers, saves and shutdown/restart on a copy before opting in. Merge these settings into the existing `async` section in `config/Experimental-SB.yml` and restart.

```yaml
async:
  auto-thread-allocation: false
  parallel-world-ticking:
    enable: true
    active-worlds: true
    thread-count: 4
    disable-hard-throw: false
    disable-world-time-packet-reuse: false
```

At least two workers are required. Synchronous plugin callbacks and protected cross-world operations pause the batch and run on the server thread. Frequent handoffs can reduce throughput. Set `active-worlds` to `false` and restart to restore conservative scheduling. This is independent of SIMD.

## Plugin development

The Gradle modules are `snowball-api` and `snowball-server`. If your plugin uses only Bukkit or Paper APIs, its imports do not change. If it uses the fork's old extension API, update its imports to `org.snowballmc.snowball` and rebuild it against SnowBall. Legacy extension API binaries are not automatically remapped.

To use a local copy of the API, run `./gradlew :snowball-api:publishToMavenLocal` after applying the patches. Then add `mavenLocal()` to your development repositories and use the following dependency, matching the version in [gradle.properties](gradle.properties):

```kotlin
dependencies {
    compileOnly("org.snowballmc.snowball:snowball-api:26.3-R0.1-SNAPSHOT")
}
```

The Maven version naming convention does not determine the upstream Paper release channel. Releases are distributed via GitHub; remote Maven publishing is opt-in via `snowballMavenUrl` and the `SNOWBALL_MAVEN_USERNAME` and `SNOWBALL_MAVEN_PASSWORD` environment variables.

Run `./gradlew :snowball-api:test :snowball-server:test` to verify your changes. See [Contributing](docs/CONTRIBUTING.md) for the patch workflow and [LICENSE](LICENSE.md) for licensing and upstream attribution.

## Credits

<p align="center">
  <img src="docs/snowball-credits.svg" width="840" alt="SnowBall credits: Leaves is the server base, Leaf contributed fast paths and fixes, and EtheriumMC inspired independent culling and sensor experiments. Of 20 mods reviewed, 9 were ported, 3 were covered upstream, 5 were not ported, and 3 were deferred. The ports include biome locate and column sampling work inspired by MoePus's BiomeSpy.">
</p>

Sources: [Leaves](https://github.com/LeavesMC/Leaves) · [Leaf](https://github.com/Winds-Studio/Leaf) · [EtheriumMC](https://github.com/deivaxxx/EtheriumMC).

The [original 19-mod review](docs/optimization-mod-porting-spec.md#47-最终裁决总表v13) predates BiomeSpy. [MoePus's BiomeSpy 26.1 source](https://github.com/MoePus/BiomeSpy/tree/77249eff02fb7cf9e971108309cfd2337753fe22) inspired SnowBall's independent 26.3 implementation for biome locate and column sampling.
