package io.github.evildarkarchon.jbsa.cli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.evildarkarchon.jbsa.CompatibilityProfile;
import io.github.evildarkarchon.jbsa.PackOptions;
import io.github.evildarkarchon.jbsa.cli.CliTestRunner.Result;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * Exercises CLI observations in-process through CliApplication against real BethesdaArchives, plus
 * one focused packaged-JAR smoke test for Main.main.
 */
class MainTest {
  @TempDir Path temporary;

  /** The SSE selector exposes version 105 and family-default LZ4-frame round trips. */
  @Test
  void packsAndUnpacksSseLz4Frame() throws Exception {
    for (String codec : List.of("-z", "-z:lz4f")) {
      Path source = Files.createTempDirectory(temporary, "sse-source");
      Files.createDirectories(source.resolve("meshes"));
      Files.writeString(source.resolve("meshes/a.nif"), "payload".repeat(10_000));
      Path archive = temporary.resolve(source.getFileName() + ".bsa");
      Result packed =
          run("pack", source.toString(), archive.toString(), "-sse", codec, "--no-progress");
      assertEquals(0, packed.status(), packed.error());
      assertTrue(packed.output().contains("Selector: -sse"));
      Result dumped = run(archive.toString(), "-dump");
      assertEquals(0, dumped.status(), dumped.error());
      assertTrue(dumped.output().contains("Family: SSE_BSA"));
      assertTrue(dumped.output().contains("Version: 105"));
      assertTrue(dumped.output().contains("Codec: LZ4_FRAME"));
      assertTrue(dumped.output().contains("Folder padding before offset: 0"));
      Path destination = Files.createTempDirectory(temporary, "sse-output");
      Result unpacked = run("unpack", archive.toString(), destination.toString(), "--no-progress");
      assertEquals(0, unpacked.status(), unpacked.error());
      assertEquals("payload".repeat(10_000), Files.readString(destination.resolve("meshes/a.nif")));
    }
  }

  /** Family-specific codec spellings reject contradictions at the invocation boundary. */
  @Test
  void rejectsInvalidSseCodecCombinations() throws Exception {
    for (String[] options :
        List.of(
            new String[] {"-sse", "-z:zlib"},
            new String[] {"-sse", "-z:lz4"},
            new String[] {"-tes4", "-z:lz4f"},
            new String[] {"-sse", "-tes5"})) {
      var args =
          new ArrayList<>(List.of("pack", "missing", temporary.resolve("absent.bsa").toString()));
      args.addAll(List.of(options));
      Result result = run(args.toArray(String[]::new));
      assertEquals(2, result.status(), result.error());
      assertEquals("", result.output());
    }
  }

  /** The compatibility profile places SSE after legacy Skyrim and before Fallout 4. */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void profileSelectsSseBetweenVersion104AndFallout4() throws Exception {
    for (String[] order :
        List.of(
            new String[] {"-fo4", "-sse"},
            new String[] {"-sse", "-fo4"},
            new String[] {"-fo4dds", "-sse"})) {
      Path source = Files.createTempDirectory(temporary, "sse-priority-source");
      Files.createDirectories(source.resolve("meshes"));
      Files.writeString(source.resolve("meshes/a.nif"), "one");
      Path archive = temporary.resolve(source.getFileName() + ".bsa");
      var args =
          new ArrayList<>(
              List.of(
                  "--compatibility-profile=bsarch-1.0/v1",
                  "pack",
                  source.toString(),
                  archive.toString()));
      args.addAll(List.of(order));
      Result result = run(args.toArray(String[]::new));
      assertEquals(0, result.status(), result.error());
      assertTrue(run(archive.toString()).output().contains("Family: SSE_BSA"));
    }
  }

  /** Each legacy game spelling selects version 104 and survives as a pack observation. */
  @Test
  void packsAndUnpacksVersion104Aliases() throws Exception {
    for (String selector : List.of("-fo3", "-FNV", "-tes5")) {
      for (boolean compressed : List.of(false, true)) {
        Path source = Files.createTempDirectory(temporary, "bsa68-source");
        Files.createDirectory(source.resolve("meshes"));
        Files.writeString(source.resolve("meshes/a.nif"), "payload".repeat(100));
        Path archive = temporary.resolve(source.getFileName() + ".bsa");
        var args =
            new ArrayList<>(
                List.of(
                    "pack",
                    source.toString(),
                    archive.toString(),
                    selector,
                    "-af:103",
                    "-ff:1",
                    "--no-progress"));
        if (compressed) args.add("-z:zlib");
        Result packed = run(args.toArray(String[]::new));
        assertEquals(0, packed.status(), packed.error());
        assertTrue(packed.output().contains("Selector: " + selector), packed.output());
        Result dumped = run(archive.toString(), "-dump");
        assertEquals(0, dumped.status(), dumped.error());
        assertTrue(dumped.output().contains("Family: FO3_FNV_SKYRIM_LE_BSA"));
        assertTrue(dumped.output().contains("Version: 104"));
        assertTrue(dumped.output().contains("Codec: " + (compressed ? "ZLIB" : "STORED")));
        Path destination = Files.createTempDirectory(temporary, "bsa68-output");
        Result unpacked =
            run("unpack", archive.toString(), destination.toString(), "--no-progress");
        assertEquals(0, unpacked.status(), unpacked.error());
        assertEquals("payload".repeat(100), Files.readString(destination.resolve("meshes/a.nif")));
      }
    }
  }

  /** Profile family priority must include version 104 and select its earliest-priority alias. */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void profileSelectsVersion104BetweenTes4AndFallout4() throws Exception {
    for (String[] order :
        List.of(
            new String[] {"-fo4", "-tes5", "-FNV", "-fo3"},
            new String[] {"-fo3", "-FNV", "-tes5", "-fo4"},
            new String[] {"-fo4", "-tes5", "-FNV"},
            new String[] {"-FNV", "-tes5", "-fo4"},
            new String[] {"-fo3", "-tes4"},
            new String[] {"-tes4", "-fo3"})) {
      Path source = Files.createTempDirectory(temporary, "priority-source");
      Files.createDirectories(source.resolve("meshes"));
      Files.writeString(source.resolve("meshes/a.nif"), "one");
      Path archive = temporary.resolve(source.getFileName() + ".bsa");
      var args =
          new ArrayList<>(
              List.of(
                  "--compatibility-profile=bsarch-1.0/v1",
                  "pack",
                  source.toString(),
                  archive.toString()));
      args.addAll(List.of(order));
      Result result = run(args.toArray(String[]::new));
      assertEquals(0, result.status(), result.error());
      boolean tes4 = List.of(order).contains("-tes4");
      assertTrue(
          run(archive.toString())
              .output()
              .contains("Family: " + (tes4 ? "TES4_BSA" : "FO3_FNV_SKYRIM_LE_BSA")));
      if (!tes4)
        assertTrue(
            result
                .output()
                .contains("Selector: " + (List.of(order).contains("-fo3") ? "-fo3" : "-FNV")));
    }
  }

  /**
   * Aliases are still family switches, so safe syntax rejects repetition and incompatible codecs.
   */
  @Test
  void rejectsConflictingVersion104Aliases() throws Exception {
    for (String[] options :
        List.of(
            new String[] {"-fo3", "-fnv"},
            new String[] {"-tes5", "-tes5"},
            new String[] {"-fnv", "-tes4"},
            new String[] {"-fo3", "-z:lz4"},
            new String[] {"-tes5", "-z:lz4f"})) {
      var args =
          new ArrayList<>(List.of("pack", "missing", temporary.resolve("absent.bsa").toString()));
      args.addAll(List.of(options));
      Result result = run(args.toArray(String[]::new));
      assertEquals(2, result.status(), result.error());
      assertEquals("", result.output());
    }
  }

  /** DDS family selection defaults to compressed PC output and exposes texture chunk facts. */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void packsDdsWithMandatoryDefaultCompression() throws Exception {
    Path source = Files.createDirectories(temporary.resolve("dds-input/Textures"));
    var bytes = java.nio.ByteBuffer.allocate(136).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    bytes
        .putInt(0, 0x20534444)
        .putInt(4, 124)
        .putInt(12, 1)
        .putInt(16, 1)
        .putInt(28, 1)
        .putInt(76, 32)
        .putInt(80, 4)
        .putInt(84, 0x31545844);
    Files.write(source.resolve("Small.dds"), bytes.array());
    Path archive = temporary.resolve("dds.ba2");
    Result packed = run("pack", source.getParent().toString(), archive.toString(), "-fo4dds");
    assertEquals(0, packed.status(), packed.error());
    Result dumped = run(archive.toString(), "-dump");
    assertEquals(0, dumped.status(), dumped.error());
    assertTrue(dumped.output().contains("Subtype: DX10"));
    assertTrue(dumped.output().contains("Target: PC"));
    assertTrue(dumped.output().contains("Codec: ZLIB"));
    assertTrue(dumped.output().contains("Dimensions: 1x1"));
    assertTrue(dumped.output().contains("DDS flags: 0"));
    assertTrue(dumped.output().contains("Mip range: 0..0"));
    Path xboxNamed = temporary.resolve("dds_xbox.ba2");
    Files.copy(archive, xboxNamed);
    Result safeXboxInfo = run(xboxNamed.toString());
    assertEquals(0, safeXboxInfo.status(), safeXboxInfo.error());
    assertTrue(safeXboxInfo.output().contains("Target: PC"), safeXboxInfo.output());
    Result xboxInfo = run("--compatibility-profile=bsarch-1.0/v1", xboxNamed.toString());
    assertEquals(0, xboxInfo.status(), xboxInfo.error());
    assertTrue(xboxInfo.output().contains("Target: XBOX"), xboxInfo.output());
    Files.writeString(source.resolve("Other.txt"), "not a texture");
    Path rejected = temporary.resolve("non-dds.ba2");
    Result invalid = run("pack", source.getParent().toString(), rejected.toString(), "-fo4dds");
    assertEquals(1, invalid.status(), invalid.error());
    assertTrue(Files.notExists(rejected));
  }

  /**
   * Safe CLI inspection renders Target: PC from ArchiveInspection even for _xbox.-named FO4 and
   * Starfield DDS BA2 archives and omits Target: for non-DDS archives.
   */
  @Test
  void inspectRendersResolvedPcTargetWithoutProfileForDdsArchives() throws Exception {
    Path source = Files.createDirectories(temporary.resolve("dds-target-input/Textures"));
    var bytes = java.nio.ByteBuffer.allocate(136).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    bytes
        .putInt(0, 0x20534444)
        .putInt(4, 124)
        .putInt(12, 1)
        .putInt(16, 1)
        .putInt(28, 1)
        .putInt(76, 32)
        .putInt(80, 4)
        .putInt(84, 0x31545844);
    Files.write(source.resolve("Small.dds"), bytes.array());
    for (String selector : List.of("-fo4dds", "-sf1dds")) {
      Path archive = temporary.resolve("safe" + selector + "_xbox.ba2");
      Result packed = run("pack", source.getParent().toString(), archive.toString(), selector);
      assertEquals(0, packed.status(), packed.error());
      Result inspected = run(archive.toString());
      assertEquals(0, inspected.status(), inspected.error());
      assertTrue(inspected.output().contains("Target: PC"), inspected.output());
    }
    Path generalArchive = temporary.resolve("safe-general.ba2");
    Result packedGeneral =
        run("pack", source.getParent().toString(), generalArchive.toString(), "-fo4");
    assertEquals(0, packedGeneral.status(), packedGeneral.error());
    Result inspectedGeneral = run(generalArchive.toString());
    assertEquals(0, inspectedGeneral.status(), inspectedGeneral.error());
    assertFalse(inspectedGeneral.output().contains("Target:"), inspectedGeneral.output());
  }

  /** Profiled CLI inspection renders Target: XBOX for _xbox.-named Starfield DDS archives too. */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void profileInspectRendersResolvedTargetForStarfieldDdsArchives() throws Exception {
    Path source = Files.createDirectories(temporary.resolve("sf-dds-target-input/Textures"));
    var bytes = java.nio.ByteBuffer.allocate(136).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    bytes
        .putInt(0, 0x20534444)
        .putInt(4, 124)
        .putInt(12, 1)
        .putInt(16, 1)
        .putInt(28, 1)
        .putInt(76, 32)
        .putInt(80, 4)
        .putInt(84, 0x31545844);
    Files.write(source.resolve("Small.dds"), bytes.array());
    Path archive = temporary.resolve("sf1-dds.ba2");
    Result packed = run("pack", source.getParent().toString(), archive.toString(), "-sf1dds");
    assertEquals(0, packed.status(), packed.error());
    Result pcInfo = run("--compatibility-profile=bsarch-1.0/v1", archive.toString());
    assertEquals(0, pcInfo.status(), pcInfo.error());
    assertTrue(pcInfo.output().contains("Target: PC"), pcInfo.output());
    Path xboxArchive = temporary.resolve("sf1-dds_xbox.ba2");
    Files.copy(archive, xboxArchive);
    Result xboxInfo = run("--compatibility-profile=bsarch-1.0/v1", xboxArchive.toString());
    assertEquals(0, xboxInfo.status(), xboxInfo.error());
    assertTrue(xboxInfo.output().contains("Target: XBOX"), xboxInfo.output());
  }

  /** General BA2 commands expose compressed payloads through the public process boundary. */
  @Test
  void packsAndUnpacksFallout4GeneralZlib() throws Exception {
    Path source = Files.createDirectories(temporary.resolve("fo4-input/Meshes"));
    Files.writeString(source.resolve("A.nif"), "payload".repeat(100));
    Path archive = temporary.resolve("fo4.ba2");
    Result packed =
        run(
            "pack",
            source.getParent().toString(),
            archive.toString(),
            "-fo4",
            "-z",
            "-share:no",
            "--no-progress");
    assertEquals(0, packed.status(), packed.error());
    Result dumped = run(archive.toString(), "-dump");
    assertEquals(0, dumped.status(), dumped.error());
    assertTrue(dumped.output().contains("Family: FO4_GENERAL_BA2"));
    assertTrue(dumped.output().contains("Codec: ZLIB"));
    assertTrue(dumped.output().contains("Subtype: GNRL"));
    assertTrue(dumped.output().contains("Directory hash:"));
    Path destination = Files.createDirectory(temporary.resolve("fo4-output"));
    Result unpacked = run("unpack", archive.toString(), destination.toString(), "--no-progress");
    assertEquals(0, unpacked.status(), unpacked.error());
    assertEquals("payload".repeat(100), Files.readString(destination.resolve("Meshes/A.nif")));
  }

  /** Fallout 4 v7/v8 archives remain decode-only through dump and unpack CLI operations. */
  @Test
  void dumpsAndUnpacksFallout4VersionsSevenAndEight() throws Exception {
    Path workingDirectory = Path.of("").toAbsolutePath();
    Path repository =
        Files.isDirectory(workingDirectory.resolve("tests"))
            ? workingDirectory
            : workingDirectory.resolve("..").normalize();
    Path fixtures = repository.resolve("tests/fixtures/synthetic/artifacts/archives");
    List<DecodeFixture> cases =
        List.of(
            new DecodeFixture(
                7,
                "GNRL",
                fixtures.resolve("fo4-gnrl-v7-stored.ba2"),
                "data/readme.txt",
                "jbsa-v7-stored\n".getBytes(StandardCharsets.UTF_8)),
            new DecodeFixture(
                8,
                "GNRL",
                fixtures.resolve("fo4-gnrl-v8-zlib.hex"),
                "data/compressed.txt",
                "B".repeat(32).getBytes(StandardCharsets.UTF_8)),
            new DecodeFixture(
                7,
                "DX10",
                fixtures.resolve("fo4-dx10-v7-zlib.hex"),
                "textures/checker.dds",
                java.util.HexFormat.of().parseHex("630e873656a6ce50")),
            new DecodeFixture(
                8,
                "DX10",
                fixtures.resolve("fo4-dx10-v8-zlib.hex"),
                "textures/checker.dds",
                java.util.HexFormat.of().parseHex("630e873656a6ce50")));
    for (DecodeFixture fixture : cases) {
      Path archive =
          temporary.resolve("fo4-v" + fixture.version() + "-" + fixture.subtype() + ".ba2");
      if (fixture.source().toString().endsWith(".hex")) {
        Files.write(
            archive, java.util.HexFormat.of().parseHex(Files.readString(fixture.source()).trim()));
      } else {
        Files.copy(fixture.source(), archive);
      }
      Result dumped = run(archive.toString(), "-dump");
      assertEquals(0, dumped.status(), dumped.error());
      assertTrue(dumped.output().contains("Version: " + fixture.version()), dumped.output());
      assertTrue(dumped.output().contains("Subtype: " + fixture.subtype()), dumped.output());
      Path destination =
          Files.createDirectory(temporary.resolve("decoded-" + cases.indexOf(fixture)));
      Result unpacked = run("unpack", archive.toString(), destination.toString(), "--no-progress");
      assertEquals(0, unpacked.status(), unpacked.error());
      byte[] decoded = Files.readAllBytes(destination.resolve(fixture.entry()));
      assertArrayEquals(
          fixture.payload(),
          java.util.Arrays.copyOfRange(
              decoded, fixture.subtype().equals("DX10") ? decoded.length - 8 : 0, decoded.length));
    }
  }

  /** Starfield General CLI codec selection controls v2 versus v3/method-3 wire output. */
  @Test
  void packsAndUnpacksStarfieldGeneralVariants() throws Exception {
    Path source = Files.createDirectories(temporary.resolve("sf-input/Data"));
    String payload = "starfield".repeat(200);
    Files.writeString(source.resolve("Entry.bin"), payload);
    List<String> codecs = java.util.Arrays.asList(null, "-z", "-z:zlib", "-z:lz4");
    for (int index = 0; index < codecs.size(); index++) {
      String codec = codecs.get(index);
      Path archive = temporary.resolve("sf-" + index + ".ba2");
      var arguments =
          new ArrayList<>(
              List.of(
                  "pack",
                  source.getParent().toString(),
                  archive.toString(),
                  "-sf1",
                  "-share:no",
                  "--no-progress"));
      if (codec != null) arguments.add(4, codec);
      Result packed = run(arguments.toArray(String[]::new));
      assertEquals(0, packed.status(), packed.error());
      Result dumped = run(archive.toString(), "-dump");
      assertEquals(0, dumped.status(), dumped.error());
      assertTrue(dumped.output().contains("Family: STARFIELD_GENERAL_BA2"));
      assertTrue(dumped.output().contains("Unknown value at 24: 1"), dumped.output());
      assertTrue(
          dumped
              .output()
              .contains("Version: " + (codec != null && codec.equals("-z:lz4") ? 3 : 2)));
      assertTrue(
          dumped
              .output()
              .contains(
                  "Codec: "
                      + (codec == null ? "STORED" : codec.equals("-z:lz4") ? "LZ4_RAW" : "ZLIB")));
      assertTrue(dumped.output().contains("  Compressed: " + (codec != null)), dumped.output());
      if ("-z:lz4".equals(codec)) {
        assertTrue(dumped.output().contains("Compression method: 3"), dumped.output());
      }
      Path destination = Files.createDirectory(temporary.resolve("sf-output-" + index));
      Result unpacked = run("unpack", archive.toString(), destination.toString(), "--no-progress");
      assertEquals(0, unpacked.status(), unpacked.error());
      assertEquals(payload, Files.readString(destination.resolve("Data/Entry.bin")));
    }
  }

  /** Starfield DDS CLI defaults to raw LZ4 and retains the explicit v2 zlib alternative. */
  @Test
  void packsAndUnpacksStarfieldDdsVariants() throws Exception {
    Path textures = Files.createDirectories(temporary.resolve("sf-dds-input/Textures"));
    var source = java.nio.ByteBuffer.allocate(160).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    source
        .putInt(0, 0x20534444)
        .putInt(4, 124)
        .putInt(12, 7)
        .putInt(16, 5)
        .putInt(28, 1)
        .putInt(76, 32)
        .putInt(80, 4)
        .putInt(84, 0x31545844);
    for (int index = 128; index < source.capacity(); index++) source.put(index, (byte) index);
    Files.write(textures.resolve("Small.dds"), source.array());
    List<String> codecs = java.util.Arrays.asList(null, "-z", "-z:lz4", "-z:zlib");
    for (int index = 0; index < codecs.size(); index++) {
      String codec = codecs.get(index);
      Path archive = temporary.resolve("sf-dds-" + index + ".ba2");
      var arguments =
          new ArrayList<>(
              List.of(
                  "pack",
                  textures.getParent().toString(),
                  archive.toString(),
                  "-sf1dds",
                  "--no-progress"));
      if (codec != null) arguments.add(4, codec);
      Result packed = run(arguments.toArray(String[]::new));
      assertEquals(0, packed.status(), packed.error());
      var wire =
          java.nio.ByteBuffer.wrap(Files.readAllBytes(archive))
              .order(java.nio.ByteOrder.LITTLE_ENDIAN);
      boolean raw = codec == null || codec.equals("-z") || codec.equals("-z:lz4");
      assertEquals(raw ? 3 : 2, wire.getInt(4));
      if (raw) assertEquals(3, wire.getInt(32));
      Path destination = Files.createDirectory(temporary.resolve("sf-dds-output-" + index));
      Result unpacked = run("unpack", archive.toString(), destination.toString(), "--no-progress");
      assertEquals(0, unpacked.status(), unpacked.error());
      byte[] reconstructed = Files.readAllBytes(destination.resolve("Textures/Small.dds"));
      assertArrayEquals(
          java.util.Arrays.copyOfRange(source.array(), 128, source.capacity()),
          java.util.Arrays.copyOfRange(reconstructed, 128, reconstructed.length));
    }
  }

  /** Inapplicable BA2 flags and conflicting families fail before filesystem source access. */
  @Test
  void rejectsInvalidGeneralBa2Invocations() throws Exception {
    for (String[] options :
        List.of(
            new String[] {"-fo4", "-af:0"},
            new String[] {"-fo4", "-ff:0"},
            new String[] {"-fo4", "-z:lz4"},
            new String[] {"-fo4", "-tes4"},
            new String[] {"-fo4", "-fo4"})) {
      var args =
          new ArrayList<>(List.of("pack", "missing", temporary.resolve("absent.ba2").toString()));
      args.addAll(List.of(options));
      Result result = run(args.toArray(String[]::new));
      assertEquals(2, result.status(), result.error());
      assertEquals("", result.output());
    }
  }

  /** TES4 switches reach the public packer and inspection renders actual compression and flags. */
  @Test
  void packsAndUnpacksTes4ZlibWithDetachedDump() throws Exception {
    Path source = Files.createDirectories(temporary.resolve("tes4-input/meshes"));
    Files.writeString(source.resolve("a.nif"), "payload".repeat(100));
    Path archive = temporary.resolve("tes4.bsa");
    Result packed =
        run(
            "pack",
            source.getParent().toString(),
            archive.toString(),
            "-tes4",
            "-z",
            "-af:0x603",
            "-ff:1",
            "-share:no",
            "--no-progress");
    assertEquals(0, packed.status(), packed.error());
    Result dumped = run(archive.toString(), "-dump");
    assertEquals(0, dumped.status(), dumped.error());
    assertTrue(dumped.output().contains("Family: TES4_BSA"));
    assertTrue(dumped.output().contains("Compressed entries: 1"));
    assertTrue(dumped.output().contains("Codec: ZLIB"));
    assertTrue(dumped.output().contains("Folder hash:"));
    assertTrue(dumped.output().contains("Folder file count: 1"));
    assertTrue(dumped.output().contains("Archive flags:"));
    Path destination = Files.createDirectory(temporary.resolve("tes4-output"));
    Result unpacked = run("unpack", archive.toString(), destination.toString(), "--no-progress");
    assertEquals(0, unpacked.status(), unpacked.error());
    assertEquals("payload".repeat(100), Files.readString(destination.resolve("meshes/a.nif")));
  }

  @Test
  void noArgumentsPrintsHelpToStandardOutput() throws Exception {
    Result result = run();
    assertEquals(0, result.status());
    assertTrue(result.output().contains("pack <source1+source2+...> <archive>"));
    assertEquals("", result.error());
  }

  /** Safe family/codec parsing rejects contradictory requests before touching missing sources. */
  @Test
  void rejectsInvalidTes4SelectorsAndFlags() throws Exception {
    for (String[] options :
        List.of(
            new String[] {"-tes4", "-tes3"},
            new String[] {"-tes4", "-z:lz4"},
            new String[] {"-tes4", "-z:lz4f"},
            new String[] {"-tes4", "-af:100000000"},
            new String[] {"-tes4", "-ff:-1"},
            new String[] {"-tes4", "-af:"},
            new String[] {"-tes4", "-z", "-z:zlib"})) {
      var args =
          new ArrayList<>(List.of("pack", "missing", temporary.resolve("absent.bsa").toString()));
      args.addAll(List.of(options));
      assertEquals(2, run(args.toArray(String[]::new)).status(), args.toString());
    }
  }

  /**
   * The explicitly selected compatibility profile resolves multiple implemented families by
   * priority.
   */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void profileChoosesTes3BeforeTes4RegardlessOfSwitchOrder() throws Exception {
    for (String[] order :
        List.of(new String[] {"-tes4", "-tes3"}, new String[] {"-tes3", "-tes4"})) {
      Path source = Files.createTempDirectory(temporary, "profile-source");
      Files.writeString(source.resolve("a.txt"), "one");
      Path archive = temporary.resolve(source.getFileName() + ".bsa");
      var args =
          new ArrayList<>(
              List.of(
                  "--compatibility-profile=bsarch-1.0/v1",
                  "pack",
                  source.toString(),
                  archive.toString()));
      args.addAll(List.of(order));
      Result result = run(args.toArray(String[]::new));
      assertEquals(0, result.status(), result.error());
      assertTrue(run(archive.toString()).output().contains("Family: TES3_BSA"));
    }
  }

  /** Repeating a profile family selector preserves the same priority choice. */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void profileAcceptsRepeatedFamilySelector() throws Exception {
    Path source = Files.createDirectory(temporary.resolve("repeated-family-source"));
    Files.writeString(source.resolve("entry.txt"), "payload");
    Path archive = temporary.resolve("repeated-family.bsa");
    Result packed =
        run(
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            source.toString(),
            archive.toString(),
            "-tes3",
            "-tes3");
    assertEquals(0, packed.status(), packed.output() + packed.error());
    assertTrue(run(archive.toString()).output().contains("Family: TES3_BSA"));
  }

  @Test
  void invalidTes3InvocationsFailBeforeSourceAccess() throws Exception {
    for (String[] arguments :
        List.of(
            new String[] {"pack", "missing+", "archive.bsa", "-tes3"},
            new String[] {"pack", "missing", "archive.bsa", "-tes3", "-z"},
            new String[] {"pack", "missing", "archive.bsa", "-tes3", "-tes3"},
            new String[] {"pack", "missing", "archive.bsa", "-tes3", "-split:9"},
            new String[] {"pack", "missing", "archive.bsa", "-tes3", "-share:maybe"},
            new String[] {"pack", "missing", "archive.bsa", "-tes3", "-f:*.txt,"},
            new String[] {"--help", "extra"},
            new String[] {"missing.bsa", "-list", "-list"})) {
      Result result = run(arguments);
      assertEquals(2, result.status(), List.of(arguments).toString());
      assertEquals("", result.output());
      assertTrue(result.error().startsWith("Error: [invocation]"));
    }
  }

  @Test
  void packAndDetachedListDumpPreserveNamesAndProduceAnArchive() throws Exception {
    Path source = Files.createDirectory(temporary.resolve("Café sources"));
    Files.writeString(source.resolve("cafe.txt"), "payload", StandardCharsets.UTF_8);
    Path archive = temporary.resolve("result.bsa");
    Result packed =
        run("PaCk", source.toString(), archive.toString(), "-TES3", "-mt:no", "--no-progress");
    assertEquals(0, packed.status(), packed.error());
    assertTrue(Files.isRegularFile(archive));
    assertTrue(packed.output().contains(archive.toAbsolutePath().toString()));
    assertTrue(packed.output().contains("bytes=" + Files.size(archive) + " entries=1"));
    Result listed = run(archive.toString(), "-LIST");
    assertEquals(0, listed.status(), listed.error());
    assertTrue(listed.output().contains("Family: TES3_BSA"));
    assertTrue(listed.output().contains("Entries: 1"));
    assertTrue(listed.output().contains("cafe.txt"));
    Result dumped = run(archive.toString(), "-dump", "-list");
    assertEquals(0, dumped.status(), dumped.error());
    assertEquals(1, dumped.output().lines().filter(line -> line.equals("cafe.txt")).count());
    assertTrue(dumped.output().contains("Decoded size: 7"));
    assertTrue(dumped.output().contains("Name hash:"));
  }

  @Test
  void unpackPublishesPayloadAndRequiresExplicitReplacement() throws Exception {
    Path source = Files.createDirectory(temporary.resolve("input"));
    Files.writeString(source.resolve("entry.txt"), "payload");
    Path archive = temporary.resolve("archive.bsa");
    assertEquals(0, run("pack", source.toString(), archive.toString(), "-tes3").status());
    Path destination = Files.createDirectory(temporary.resolve("output"));
    Result unpacked = run("unpack", archive.toString(), destination.toString(), "--no-progress");
    assertEquals(0, unpacked.status(), unpacked.error());
    assertEquals("payload", Files.readString(destination.resolve("entry.txt")));
    assertTrue(unpacked.output().contains("Published entries: 1"));
    Files.writeString(destination.resolve("entry.txt"), "predecessor");
    Result refused = run("unpack", archive.toString(), destination.toString());
    assertEquals(1, refused.status());
    assertEquals("predecessor", Files.readString(destination.resolve("entry.txt")));
    Result replaced = run("unpack", archive.toString(), destination.toString(), "--replace");
    assertEquals(0, replaced.status(), replaced.error());
    assertEquals("payload", Files.readString(destination.resolve("entry.txt")));
  }

  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void profileUsesFirstValueAndPermissiveBooleanWhileRetainingTheSourceBoundary() throws Exception {
    Path source = Files.createDirectory(temporary.resolve("profile-source"));
    Files.writeString(source.resolve("entry.txt"), "payload");
    Path archive = temporary.resolve("profile.bsa");
    Result result =
        run(
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            source.toString(),
            archive.toString(),
            "-tes3",
            "-mt:other",
            "-mt:no",
            "-split:word",
            "ignored-tail");
    assertEquals(0, result.status(), result.output() + result.error());
    assertTrue(Files.isRegularFile(archive));
    assertEquals("", result.error());
  }

  /** Repeated codec switches use the first profile value and remain invalid in safe mode. */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void profileRepeatedCodecUsesTheFirstValue() throws Exception {
    Path source = Files.createDirectories(temporary.resolve("repeated-codec-source/meshes"));
    Files.writeString(source.resolve("entry.nif"), "compressible".repeat(500));
    String profile = "--compatibility-profile=bsarch-1.0/v1";
    Path expected = temporary.resolve("first-codec-expected.bsa");
    Path repeated = temporary.resolve("first-codec-repeated.bsa");
    Path reversed = temporary.resolve("first-codec-reversed.bsa");
    Path safe = temporary.resolve("first-codec-safe.bsa");
    assertEquals(
        0,
        run(profile, "pack", source.getParent().toString(), expected.toString(), "-tes4", "-z:zlib")
            .status());
    assertEquals(
        0,
        run(
                profile,
                "pack",
                source.getParent().toString(),
                repeated.toString(),
                "-tes4",
                "-z:zlib",
                "-z:lz4f")
            .status());
    assertArrayEquals(Files.readAllBytes(expected), Files.readAllBytes(repeated));
    assertTrue(
        run(
                    profile,
                    "pack",
                    source.getParent().toString(),
                    reversed.toString(),
                    "-tes4",
                    "-z:lz4f",
                    "-z:zlib")
                .status()
            != 0);
    assertFalse(Files.exists(reversed));
    assertEquals(
        2,
        run("pack", source.getParent().toString(), safe.toString(), "-tes4", "-z:zlib", "-z:lz4f")
            .status());
    assertFalse(Files.exists(safe));
  }

  /** Profile boolean values other than no enable sharing, while safe parsing rejects them. */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void profileBooleanShareHasObservableFirstValueSemantics() throws Exception {
    Path source = Files.createDirectory(temporary.resolve("share-source"));
    Files.writeString(source.resolve("first.txt"), "identical-payload".repeat(100));
    Files.writeString(source.resolve("second.txt"), "identical-payload".repeat(100));
    String profile = "--compatibility-profile=bsarch-1.0/v1";
    Path enabled = temporary.resolve("sharing-enabled.bsa");
    Path permissive = temporary.resolve("sharing-permissive.bsa");
    Path disabled = temporary.resolve("sharing-disabled.bsa");
    Path safe = temporary.resolve("sharing-safe.bsa");
    assertEquals(
        0,
        run(profile, "pack", source.toString(), enabled.toString(), "-tes3", "-share:yes")
            .status());
    assertEquals(
        0,
        run(profile, "pack", source.toString(), permissive.toString(), "-tes3", "-share:other")
            .status());
    assertEquals(
        0,
        run(profile, "pack", source.toString(), disabled.toString(), "-tes3", "-share:no")
            .status());
    assertArrayEquals(Files.readAllBytes(enabled), Files.readAllBytes(permissive));
    assertFalse(java.util.Arrays.equals(Files.readAllBytes(enabled), Files.readAllBytes(disabled)));
    assertEquals(
        2, run("pack", source.toString(), safe.toString(), "-tes3", "-share:other").status());
    assertFalse(Files.exists(safe));
  }

  /**
   * Narrow parser-boundary check retained solely for BSARCH-1.0-V1-CLI-SPLIT-PARSE split targets
   * that cannot be distinguished without multi-GiB fixtures (-split:100 -> 8 GiB, -split:word -> 0,
   * -split -> FamilyDefault); safe -split:100 rejection runs in-process through CliApplication.
   */
  @Test
  void profileSplitParsingRetainsTheQualifiedBoundaries() {
    String[] base = {"--compatibility-profile=bsarch-1.0/v1", "pack", "source", "archive", "-tes3"};
    assertEquals(
        new PackOptions.Splitting.UpToBytes(8L << 30),
        parseValid(append(base, "-split:100")).packOptions().splitting());
    assertEquals(
        new PackOptions.Splitting.UpToBytes(0),
        parseValid(append(base, "-split:word")).packOptions().splitting());
    assertEquals(
        new PackOptions.Splitting.FamilyDefault(),
        parseValid(append(base, "-split")).packOptions().splitting());

    Path rejected = temporary.resolve("safe-split-100.bsa");
    Result safeSplit = run("pack", "source", rejected.toString(), "-tes3", "-split:100");
    assertEquals(2, safeSplit.status(), safeSplit.output());
    assertEquals("", safeSplit.output());
    assertTrue(safeSplit.error().startsWith("Error: [invocation]"), safeSplit.error());
    assertTrue(Files.notExists(rejected));
  }

  /**
   * Safe explicit zero flags stay literal at the library boundary: -af:0 fails BSA policy and -ff:0
   * writes literal zero instead of automatic file flags.
   */
  @Test
  void safeZeroFlagsRemainExplicitAtTheLibraryBoundary() throws Exception {
    assertSafeExplicitZeroFlags();
  }

  /**
   * Explicit zero flags stay literal in safe mode (-af:0 rejected, -ff:0 written as 0) and map to
   * automatic flag selection only in bsarch-1.0/v1.
   */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void profileZeroFlagsDoNotChangeSafeExplicitZero() throws Exception {
    Path source = assertSafeExplicitZeroFlags();

    Path profiledZero = temporary.resolve("profile-zero.bsa");
    Result profiled =
        run(
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            source.toString(),
            profiledZero.toString(),
            "-tes4",
            "-af:0",
            "-ff:0");
    assertEquals(0, profiled.status(), profiled.output() + profiled.error());
    assertEquals("", profiled.error());

    Path profiledAutomatic = temporary.resolve("profile-automatic.bsa");
    Result omitted =
        run(
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            source.toString(),
            profiledAutomatic.toString(),
            "-tes4");
    assertEquals(0, omitted.status(), omitted.output() + omitted.error());
    assertArrayEquals(Files.readAllBytes(profiledAutomatic), Files.readAllBytes(profiledZero));

    Result inspectedProfiled = run(profiledZero.toString());
    assertEquals(0, inspectedProfiled.status(), inspectedProfiled.error());
    assertTrue(inspectedProfiled.output().contains("File flags: 1"), inspectedProfiled.output());
  }

  /** Verifies safe -af:0 rejection and literal -ff:0 preservation against real jbsa. */
  private Path assertSafeExplicitZeroFlags() throws Exception {
    Path source = Files.createTempDirectory(temporary, "zero-flags-source");
    Path meshes = Files.createDirectory(source.resolve("meshes"));
    Files.writeString(meshes.resolve("a.nif"), "payload");

    Path safeArchiveFlagsZero = temporary.resolve(source.getFileName() + "-safe-af-zero.bsa");
    Result rejectedAf =
        run("pack", source.toString(), safeArchiveFlagsZero.toString(), "-tes4", "-af:0");
    assertEquals(1, rejectedAf.status(), rejectedAf.output() + rejectedAf.error());
    assertEquals("", rejectedAf.output());
    assertTrue(rejectedAf.error().contains("bsa.invalid-archive-flags"), rejectedAf.error());
    assertTrue(Files.notExists(safeArchiveFlagsZero));

    Path safeFileFlagsZero = temporary.resolve(source.getFileName() + "-safe-ff-zero.bsa");
    Result explicitFfZero =
        run("pack", source.toString(), safeFileFlagsZero.toString(), "-tes4", "-ff:0");
    assertEquals(0, explicitFfZero.status(), explicitFfZero.error());
    Result inspectedExplicitFfZero = run(safeFileFlagsZero.toString());
    assertEquals(0, inspectedExplicitFfZero.status(), inspectedExplicitFfZero.error());
    assertTrue(
        inspectedExplicitFfZero.output().contains("File flags: 0"),
        inspectedExplicitFfZero.output());

    Path safeAutomatic = temporary.resolve(source.getFileName() + "-safe-automatic.bsa");
    Result automaticSafe = run("pack", source.toString(), safeAutomatic.toString(), "-tes4");
    assertEquals(0, automaticSafe.status(), automaticSafe.error());
    Result inspectedAutomatic = run(safeAutomatic.toString());
    assertEquals(0, inspectedAutomatic.status(), inspectedAutomatic.error());
    assertTrue(inspectedAutomatic.output().contains("File flags: 1"), inspectedAutomatic.output());
    return source;
  }

  private static Invocation parseValid(String[] arguments) {
    Invocation.Result result = Invocation.parse(arguments);
    if (result instanceof Invocation.Result.Parsed(Invocation invocation)) {
      return invocation;
    }
    throw new AssertionError("Expected parsed invocation, got: " + result);
  }

  /** Only an existing malformed archive earns the profile's information-error zero status. */
  @Test
  void profileArchiveInformationFailureExitsZero() throws Exception {
    Path missing = temporary.resolve("missing.bsa");
    Result safe = run(missing.toString());
    assertEquals(1, safe.status());
    Result missingProfiled = run("--compatibility-profile=bsarch-1.0/v1", missing.toString());
    assertEquals(1, missingProfiled.status());
    assertTrue(missingProfiled.output().contains("Error: ["), missingProfiled.output());
    assertEquals("", missingProfiled.error());

    Path malformed = Files.write(temporary.resolve("malformed.bsa"), new byte[] {1, 2, 3, 4});
    Result profiled = run("--compatibility-profile=bsarch-1.0/v1", malformed.toString());
    assertEquals(0, profiled.status());
    assertTrue(profiled.output().contains("Error: ["), profiled.output());
    assertEquals("", profiled.error());
  }

  /** Safe and profiled information keep warning identifiers but select distinct output streams. */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void profilePlacesArchiveWarningsOnStandardOutput() throws Exception {
    Path archive = temporary.resolve("warning.bsa");
    Files.write(
        archive,
        java.util.HexFormat.of()
            .parseHex(
                "00010000 0e000000 01000000 01000000 00000000 01000000 6100 0000000000000000 07 ff"
                    .replace(" ", "")));
    Result safe = run(archive.toString());
    Result profiled = run("--compatibility-profile=bsarch-1.0/v1", archive.toString());
    assertEquals(0, safe.status(), safe.error());
    assertEquals(0, profiled.status(), profiled.output());
    for (String identifier :
        List.of(
            "tes3.name-offset-inconsistency", "tes3.stored-hash-mismatch", "tes3.trailing-data")) {
      assertTrue(safe.error().contains("Warning: [" + identifier + "]"), safe.error());
      assertTrue(profiled.output().contains("Warning: [" + identifier + "]"), profiled.output());
    }
    assertFalse(safe.output().contains("Warning: ["));
    assertEquals("", profiled.error());

    Path sound = temporary.resolve("sound-warning.bsa");
    Files.write(
        sound,
        java.util.HexFormat.of()
            .parseHex(
                "00010000 14000000 01000000 01000000 00000000 00000000 536f556e445c6100 0000000000000000 07"
                    .replace(" ", "")));
    Result safeSound = run(sound.toString(), "-list");
    Result profileSound = run("--compatibility-profile=bsarch-1.0/v1", sound.toString(), "-list");
    assertEquals(0, safeSound.status(), safeSound.error());
    assertEquals(0, profileSound.status(), profileSound.output());
    assertTrue(safeSound.error().contains("Warning: [tes3.unsupported-asset-root]"));
    assertTrue(profileSound.output().contains("Warning: [tes3.unsupported-asset-root]"));
    assertEquals("", profileSound.error());
  }

  /** The selected profile places invocation errors on the qualified reference stream. */
  @Test
  void profilePlacesInvalidInvocationOnStandardOutput() throws Exception {
    Path archive = temporary.resolve("invalid.bsa");
    Result invalid =
        run(
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            "missing",
            archive.toString(),
            "-tes3",
            "-z");
    assertEquals(2, invalid.status());
    assertTrue(invalid.output().startsWith("Error: [invocation]"), invalid.output());
    assertEquals("", invalid.error());
    assertTrue(Files.notExists(archive));
  }

  /** Empty plus components remain usage errors before profile source omission can run. */
  @Test
  void profileRejectsEmptyPackSourceComponent() throws Exception {
    Path archive = temporary.resolve("empty-component.bsa");
    Result invalid =
        run(
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            "missing+",
            archive.toString(),
            "-tes3");
    assertEquals(2, invalid.status());
    assertTrue(invalid.output().contains("Empty pack source component"), invalid.output());
    assertEquals("", invalid.error());
    assertTrue(Files.notExists(archive));
  }

  /** Only the explicit profile ignores unknown long switches after required operands. */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void profileIgnoresUnknownLongTailSwitch() throws Exception {
    Path source = Files.createDirectory(temporary.resolve("source"));
    Files.writeString(source.resolve("entry.txt"), "payload");
    Path safeArchive = temporary.resolve("safe.bsa");
    Result safe =
        run("pack", source.toString(), safeArchive.toString(), "-tes3", "--oracle-unknown");
    assertEquals(2, safe.status());
    assertTrue(Files.notExists(safeArchive));

    Path profileArchive = temporary.resolve("profile.bsa");
    Result profiled =
        run(
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            source.toString(),
            profileArchive.toString(),
            "-tes3",
            "--oracle-unknown",
            "extra-tail");
    assertEquals(0, profiled.status(), profiled.output() + profiled.error());
    assertTrue(Files.isRegularFile(profileArchive));
  }

  /** Repeated unknown switches and extra operands remain ignored by the selected profile. */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void profileIgnoresRepeatedUnknownTailArguments() throws Exception {
    Path source = Files.createDirectory(temporary.resolve("repeated-tail-source"));
    Files.writeString(source.resolve("entry.txt"), "payload");
    List<List<String>> tails =
        List.of(List.of("--vendor-flag", "--vendor-flag"), List.of("extra-tail", "extra-tail"));
    for (int index = 0; index < tails.size(); index++) {
      Path archive = temporary.resolve("repeated-tail-" + index + ".bsa");
      var arguments =
          new ArrayList<>(
              List.of(
                  "--compatibility-profile=bsarch-1.0/v1",
                  "pack",
                  source.toString(),
                  archive.toString(),
                  "-tes3"));
      arguments.addAll(tails.get(index));
      Result packed = run(arguments.toArray(String[]::new));
      assertEquals(0, packed.status(), tails.get(index) + ": " + packed.output() + packed.error());
      assertTrue(Files.isRegularFile(archive), archive.toString());
    }
  }

  /** Profiled packing omits unusable roots but still needs an entry after library discovery. */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void profileOmitsUnusablePackSources() throws Exception {
    Path missing = temporary.resolve("missing-source");
    Path valid = Files.createDirectory(temporary.resolve("valid-source"));
    Files.writeString(valid.resolve("entry.txt"), "payload");
    String mixed = missing + "+" + valid;
    Path safeArchive = temporary.resolve("safe.bsa");
    Result safe = run("pack", mixed, safeArchive.toString(), "-tes3");
    assertEquals(1, safe.status(), safe.error());
    assertTrue(Files.notExists(safeArchive));

    Path profiledArchive = temporary.resolve("profiled.bsa");
    Result profiled =
        run(
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            mixed,
            profiledArchive.toString(),
            "-tes3");
    assertEquals(0, profiled.status(), profiled.output() + profiled.error());
    Result listed = run(profiledArchive.toString(), "-list");
    assertEquals(0, listed.status(), listed.error());
    assertTrue(listed.output().contains("Entries: 1"));
    assertTrue(listed.output().contains("entry.txt"));

    Path malformed = temporary.resolve("malformed.bsa");
    Files.write(malformed, new byte[] {'B', 'S', 'A', 0, 0x68, 0, 0, 0});
    Path recoveredArchive = temporary.resolve("recovered.bsa");
    Result recovered =
        run(
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            malformed + "+" + valid,
            recoveredArchive.toString(),
            "-tes3");
    assertEquals(0, recovered.status(), recovered.output() + recovered.error());
    assertTrue(run(recoveredArchive.toString()).output().contains("Entries: 1"));

    Path empty = Files.createDirectory(temporary.resolve("empty-source"));
    Path emptyArchive = temporary.resolve("empty.bsa");
    Result none =
        run(
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            missing + "+" + empty,
            emptyArchive.toString(),
            "-tes3");
    assertEquals(1, none.status(), none.output());
    assertTrue(Files.notExists(emptyArchive));
  }

  /** Safe pack selects UnusableSources.FAIL; bsarch-1.0/v1 selects UnusableSources.OMIT. */
  @Test
  void packOptionsUnusableSourcesFollowsProfileSelection() {
    assertEquals(
        PackOptions.UnusableSources.FAIL,
        parseValid(new String[] {"pack", "source", "archive.bsa", "-tes3"})
            .packOptions()
            .unusableSources());
    assertEquals(
        PackOptions.UnusableSources.OMIT,
        parseValid(
                new String[] {
                  "--compatibility-profile=bsarch-1.0/v1", "pack", "source", "archive.bsa", "-tes3"
                })
            .packOptions()
            .unusableSources());
  }

  /**
   * Profiled CLI pack relies on library PathIdentity and single-pass archive admission, omitting
   * Windows junctions and repacking Starfield version 3 zlib-fallback archive sources.
   */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void profileOmitsWindowsJunctionAndRepacksStarfieldV3ZlibFallback() throws Exception {
    Path junctionTarget = Files.createDirectory(temporary.resolve("cli-junction-target"));
    Files.writeString(junctionTarget.resolve("from-junction.txt"), "junction");
    Path junction = temporary.resolve("cli-junction");
    Process mklink =
        new ProcessBuilder(
                "cmd.exe", "/c", "mklink", "/J", junction.toString(), junctionTarget.toString())
            .redirectErrorStream(true)
            .start();
    String mklinkOutput =
        new String(mklink.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, mklink.waitFor(), mklinkOutput);
    try {
      Path valid = Files.createDirectory(temporary.resolve("cli-valid-after-junction"));
      Files.writeString(valid.resolve("kept.txt"), "kept");
      Path junctionArchive = temporary.resolve("junction-omitted.bsa");
      Result junctionPacked =
          run(
              "--compatibility-profile=bsarch-1.0/v1",
              "pack",
              junction + "+" + valid,
              junctionArchive.toString(),
              "-tes3");
      assertEquals(0, junctionPacked.status(), junctionPacked.output() + junctionPacked.error());
      Result listed = run(junctionArchive.toString(), "-list");
      assertEquals(0, listed.status(), listed.error());
      assertTrue(listed.output().contains("Entries: 1"), listed.output());
      assertTrue(listed.output().contains("kept.txt"), listed.output());
      assertFalse(listed.output().contains("from-junction.txt"), listed.output());
    } finally {
      Files.deleteIfExists(junction);
    }

    Path sf3Fallback =
        Files.write(
            temporary.resolve("cli-sf3-fallback.ba2"),
            java.util.HexFormat.of()
                .parseHex(
                    ("42544458 03000000 474e524c 01000000 5400000000000000 0100000000000000 02000000 "
                            + "7400bca3 74787400 ce51b53a 00011000 4800000000000000 0c000000 01000000 0df0adba "
                            + "78da010100feff0700080008 0700 612f622e747874")
                        .replace(" ", "")));
    Path repacked = temporary.resolve("cli-repacked-sf3.bsa");
    Result repackedResult =
        run(
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            sf3Fallback.toString(),
            repacked.toString(),
            "-tes3");
    assertEquals(0, repackedResult.status(), repackedResult.output() + repackedResult.error());
    assertTrue(
        repackedResult.output().contains("Warning: [ba2.sf3-zlib-fallback]"),
        repackedResult.output());
    Path extracted = Files.createDirectory(temporary.resolve("cli-repacked-sf3-out"));
    Result unpacked = run("unpack", repacked.toString(), extracted.toString(), "--no-progress");
    assertEquals(0, unpacked.status(), unpacked.error());
    assertArrayEquals(new byte[] {7}, Files.readAllBytes(extracted.resolve("a/b.txt")));
  }

  /** Profile omission cannot bypass the library's explicit output-source overlap rejection. */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void profileRetainsOutputAliasesForLibrarySafetyPreflight() throws Exception {
    Path valid = Files.createDirectory(temporary.resolve("valid-source"));
    Files.writeString(valid.resolve("entry.txt"), "payload");
    for (String alias : List.of("archive.bsa", "archive2.bsa")) {
      Path archive = temporary.resolve("archive.bsa");
      Result result =
          run(
              "--compatibility-profile=bsarch-1.0/v1",
              "pack",
              temporary.resolve(alias) + "+" + valid,
              archive.toString(),
              "-tes3");
      assertEquals(1, result.status(), result.output());
      assertTrue(result.output().contains("source.output-overlap"), result.output());
      assertTrue(Files.notExists(archive));
    }
  }

  /**
   * Focused packaged-JAR subprocess smoke test verifying Main.main across the built jbsa-cli module
   * path and ThinCliLaunchArguments: System.exit statuses (0, 1, 2), UTF-8 stdio capture, and the
   * packaged JPMS --version descriptor version plus compatibility profile digest.
   */
  @Test
  void versionReportsArtifactAndProfileAndOperationalFailuresUseStderr() throws Exception {
    Result version = runPackagedJar("--VERSION");
    assertEquals(0, version.status(), version.error());
    assertTrue(
        version.output().startsWith("JBSA " + System.getProperty("jbsa.version")),
        version.output());
    assertTrue(
        version
            .output()
            .contains(
                "bsarch-1.0/v1 SHA-256 " + CompatibilityProfile.BSARCH_1_0_V1.contentDigest()),
        version.output());
    assertEquals("", version.error());

    Path missing = temporary.resolve("café-missing.bsa");
    Result missingSafe = runPackagedJar(missing.toString());
    assertEquals(1, missingSafe.status(), missingSafe.output());
    assertEquals("", missingSafe.output());
    assertTrue(missingSafe.error().startsWith("Error: [source]"), missingSafe.error());
    assertTrue(missingSafe.error().contains("phase=PREFLIGHT"), missingSafe.error());
    assertTrue(missingSafe.error().contains("café-missing.bsa"), missingSafe.error());

    Result missingProfiled =
        runPackagedJar("--compatibility-profile=bsarch-1.0/v1", missing.toString());
    assertEquals(1, missingProfiled.status(), missingProfiled.error());
    assertTrue(missingProfiled.output().startsWith("Error: [source]"), missingProfiled.output());
    assertTrue(missingProfiled.output().contains("café-missing.bsa"), missingProfiled.output());
    assertEquals("", missingProfiled.error());

    Result invalid = runPackagedJar("pack", "missing");
    assertEquals(2, invalid.status(), invalid.output());
    assertEquals("", invalid.output());
    assertTrue(invalid.error().startsWith("Error: [invocation]"), invalid.error());
  }

  /**
   * Every writable family produces identical archive bytes and semantic CLI records with one or
   * automatic workers. The DDS sources use valid, distinct textures so this exercises real chunk
   * compression rather than an empty or rejected pack request.
   */
  @Test
  void workerSelectionPreservesCrossFamilyObservationsAndBytes() throws Exception {
    List<WorkerCase> cases =
        List.of(
            new WorkerCase("-tes3", null, false),
            new WorkerCase("-tes4", "-z:zlib", false),
            new WorkerCase("-fo3", "-z:zlib", false),
            new WorkerCase("-sse", "-z:lz4f", false),
            new WorkerCase("-fo4", "-z:zlib", false),
            new WorkerCase("-fo4dds", "-z:zlib", true),
            new WorkerCase("-sf1", "-z:lz4", false),
            new WorkerCase("-sf1dds", "-z:lz4", true));
    for (WorkerCase testCase : cases) {
      String name = testCase.selector().substring(1);
      Path source = Files.createDirectory(temporary.resolve(name + "-workers-source"));
      Path entries = Files.createDirectory(source.resolve(testCase.dds() ? "Textures" : "meshes"));
      for (int index = 0; index < 4; index++) {
        Path entry = entries.resolve("entry" + index + (testCase.dds() ? ".dds" : ".nif"));
        if (testCase.dds()) {
          Files.write(entry, workerDdsFixture(index));
        } else {
          Files.writeString(entry, ("payload-" + index).repeat(2_048));
        }
      }
      String extension =
          testCase.selector().contains("fo4") || testCase.selector().contains("sf1")
              ? ".ba2"
              : ".bsa";
      Path singleArchive = temporary.resolve(name + "-single" + extension);
      Path automaticArchive = temporary.resolve(name + "-automatic" + extension);
      List<String> singleArguments =
          new ArrayList<>(
              List.of("pack", source.toString(), singleArchive.toString(), testCase.selector()));
      List<String> automaticArguments =
          new ArrayList<>(
              List.of("pack", source.toString(), automaticArchive.toString(), testCase.selector()));
      if (testCase.codec() != null) {
        singleArguments.add(testCase.codec());
        automaticArguments.add(testCase.codec());
      }
      singleArguments.addAll(List.of("-mt:no", "--no-progress"));
      automaticArguments.addAll(List.of("-mt:yes", "--no-progress"));
      Result single = run(singleArguments.toArray(String[]::new));
      Result automatic = run(automaticArguments.toArray(String[]::new));
      assertEquals(0, single.status(), name + ": " + single.error());
      assertEquals(0, automatic.status(), name + ": " + automatic.error());
      assertEquals(
          structuredDiagnostics(single.error()),
          structuredDiagnostics(automatic.error()),
          name + " diagnostics");
      assertArrayEquals(
          Files.readAllBytes(singleArchive), Files.readAllBytes(automaticArchive), name);
      assertEquals(
          normalizedArchiveObservation(single.output(), singleArchive),
          normalizedArchiveObservation(automatic.output(), automaticArchive),
          name + " pack observation");

      Result singleDump = run(singleArchive.toString(), "-dump");
      Result automaticDump = run(automaticArchive.toString(), "-dump");
      assertEquals(0, singleDump.status(), name + ": " + singleDump.error());
      assertEquals(0, automaticDump.status(), name + ": " + automaticDump.error());
      assertEquals(
          normalizedArchiveObservation(singleDump.output(), singleArchive),
          normalizedArchiveObservation(automaticDump.output(), automaticArchive),
          name + " dump observation");

      Path singleDestination = Files.createDirectory(temporary.resolve(name + "-single-output"));
      Path automaticDestination =
          Files.createDirectory(temporary.resolve(name + "-automatic-output"));
      Result singleUnpack =
          run(
              "unpack",
              singleArchive.toString(),
              singleDestination.toString(),
              "-mt:no",
              "--no-progress");
      Result automaticUnpack =
          run(
              "unpack",
              automaticArchive.toString(),
              automaticDestination.toString(),
              "-mt:yes",
              "--no-progress");
      assertEquals(0, singleUnpack.status(), name + ": " + singleUnpack.error());
      assertEquals(0, automaticUnpack.status(), name + ": " + automaticUnpack.error());
      assertEquals(
          normalizedArchiveObservation(singleUnpack.output(), singleDestination),
          normalizedArchiveObservation(automaticUnpack.output(), automaticDestination),
          name + " unpack observation");
      List<Path> singleFiles;
      List<Path> automaticFiles;
      try (var paths = Files.walk(singleDestination)) {
        singleFiles =
            paths.filter(Files::isRegularFile).map(singleDestination::relativize).sorted().toList();
      }
      try (var paths = Files.walk(automaticDestination)) {
        automaticFiles =
            paths
                .filter(Files::isRegularFile)
                .map(automaticDestination::relativize)
                .sorted()
                .toList();
      }
      assertEquals(singleFiles, automaticFiles, name + " extracted tree");
      for (Path entry : singleFiles) {
        assertArrayEquals(
            Files.readAllBytes(singleDestination.resolve(entry)),
            Files.readAllBytes(automaticDestination.resolve(entry)),
            name + " extracted " + entry);
      }
    }
  }

  /** Redirected stderr and --no-progress suppress presentation without changing archive output. */
  @Test
  void redirectedProgressDoesNotChangePackResults() throws Exception {
    Path source = Files.createDirectory(temporary.resolve("progress-source"));
    Files.writeString(source.resolve("entry.txt"), "payload".repeat(100));
    Path ordinary = temporary.resolve("progress-ordinary.bsa");
    Path suppressed = temporary.resolve("progress-suppressed.bsa");
    Result first = run("pack", source.toString(), ordinary.toString(), "-tes3");
    Result second = run("pack", source.toString(), suppressed.toString(), "-tes3", "--no-progress");
    assertEquals(0, first.status(), first.output() + first.error());
    assertEquals(0, second.status(), second.output() + second.error());
    assertFalse(first.error().contains("Progress:"));
    assertFalse(second.error().contains("Progress:"));
    assertArrayEquals(Files.readAllBytes(ordinary), Files.readAllBytes(suppressed));
    assertEquals(
        normalizedArchiveObservation(first.output(), ordinary),
        normalizedArchiveObservation(second.output(), suppressed));
  }

  /** Archive and directory sources retain operand order when a basename filter selects entries. */
  @Test
  void archiveSourceOverlayAndBasenameFilterReachTheLibrary() throws Exception {
    Path base = Files.createDirectory(temporary.resolve("overlay-base"));
    Files.writeString(base.resolve("common.txt"), "base");
    Files.writeString(base.resolve("old.txt"), "old");
    Files.writeString(base.resolve("excluded.bin"), "excluded");
    Path baseArchive = temporary.resolve("base.bsa");
    Result first = run("pack", base.toString(), baseArchive.toString(), "-tes3");
    assertEquals(0, first.status(), first.error());

    Path overlay = Files.createDirectory(temporary.resolve("overlay-later"));
    Files.writeString(overlay.resolve("common.txt"), "replacement");
    Files.writeString(overlay.resolve("new.txt"), "new");
    Files.writeString(overlay.resolve("selected.BIN"), "selected");
    Files.writeString(overlay.resolve("also-excluded.bin"), "excluded");
    Path combined = temporary.resolve("combined.bsa");
    Result packed =
        run(
            "pack",
            baseArchive + "+" + overlay,
            combined.toString(),
            "-tes3",
            "-f:*.TXT,selected.?in",
            "--no-progress");
    assertEquals(0, packed.status(), packed.error());
    Path destination = Files.createDirectory(temporary.resolve("overlay-output"));
    Result unpacked = run("unpack", combined.toString(), destination.toString());
    assertEquals(0, unpacked.status(), unpacked.error());
    assertEquals("replacement", Files.readString(destination.resolve("common.txt")));
    assertEquals("old", Files.readString(destination.resolve("old.txt")));
    assertEquals("new", Files.readString(destination.resolve("new.txt")));
    // TES3 stores canonical lowercase names, so the unpacked spelling is lowercase on every host.
    assertEquals("selected", Files.readString(destination.resolve("selected.bin")));
    assertTrue(Files.notExists(destination.resolve("excluded.bin")));
    assertTrue(Files.notExists(destination.resolve("also-excluded.bin")));
  }

  /** Omitting unpack's destination selects the archive's containing directory. */
  @Test
  void unpackDefaultsToArchiveContainingDirectory() throws Exception {
    Path source = Files.createDirectories(temporary.resolve("default-source/meshes"));
    Files.writeString(source.resolve("default-entry.txt"), "destination payload");
    Path archive = temporary.resolve("default-destination.bsa");
    Result packed = run("pack", source.getParent().toString(), archive.toString(), "-tes3");
    assertEquals(0, packed.status(), packed.error());

    Result unpacked = run("unpack", archive.toString(), "--no-progress");
    assertEquals(0, unpacked.status(), unpacked.error());
    assertTrue(
        unpacked.output().contains("Destination: " + temporary.toAbsolutePath().normalize()));
    assertTrue(unpacked.output().contains("Published entries: 1"), unpacked.output());
    assertEquals(
        "destination payload", Files.readString(temporary.resolve("meshes/default-entry.txt")));
  }

  /** The complete profile selects implicit replacement for both pack and unpack mutations. */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void profileImplicitlyReplacesPackAndUnpackTargets() throws Exception {
    String profile = "--compatibility-profile=bsarch-1.0/v1";
    Path source = Files.createDirectory(temporary.resolve("replace-source"));
    Path entry = source.resolve("entry.txt");
    Files.writeString(entry, "first");
    Path archive = temporary.resolve("replace-profile.bsa");
    Result first = run(profile, "pack", source.toString(), archive.toString(), "-tes3");
    assertEquals(0, first.status(), first.output() + first.error());
    byte[] predecessor = Files.readAllBytes(archive);

    Files.writeString(entry, "second");
    Result safe = run("pack", source.toString(), archive.toString(), "-tes3");
    assertEquals(1, safe.status(), safe.error());
    assertArrayEquals(predecessor, Files.readAllBytes(archive));
    Result second = run(profile, "pack", source.toString(), archive.toString(), "-tes3");
    assertEquals(0, second.status(), second.output() + second.error());
    assertTrue(!java.util.Arrays.equals(predecessor, Files.readAllBytes(archive)));

    Path destination = Files.createDirectory(temporary.resolve("replace-output"));
    Files.writeString(destination.resolve("entry.txt"), "predecessor");
    Result unpacked = run(profile, "unpack", archive.toString(), destination.toString());
    assertEquals(0, unpacked.status(), unpacked.output() + unpacked.error());
    assertEquals("second", Files.readString(destination.resolve("entry.txt")));
  }

  /** Profile zero flags retain automatic selection and a negative split packs whole entries. */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void profileZeroFlagsAndNegativeSplitPublishOnePartPerEntry() throws Exception {
    Path source = Files.createDirectories(temporary.resolve("legacy-options-source/meshes"));
    Files.writeString(source.resolve("first.nif"), "first");
    Files.writeString(source.resolve("second.nif"), "second");
    Path archive = temporary.resolve("legacy-options.bsa");
    Result packed =
        run(
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            source.getParent().toString(),
            archive.toString(),
            "-tes4",
            "-af:0",
            "-ff:0",
            "-split:-1");
    assertEquals(0, packed.status(), packed.output() + packed.error());
    assertEquals(
        2, packed.output().lines().filter(line -> line.startsWith("Archive part:")).count());
    assertTrue(Files.isRegularFile(archive));
    assertTrue(Files.isRegularFile(temporary.resolve("legacy-options2.bsa")));
    Result first = run(archive.toString());
    assertEquals(0, first.status(), first.error());
    assertTrue(first.output().contains("Entries: 1"), first.output());
    Path automatic = temporary.resolve("automatic-options.bsa");
    Result omittedFlags =
        run(
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            source.getParent().toString(),
            automatic.toString(),
            "-tes4",
            "-split:-1");
    assertEquals(0, omittedFlags.status(), omittedFlags.output() + omittedFlags.error());
    assertArrayEquals(Files.readAllBytes(automatic), Files.readAllBytes(archive));

    Path tes3Split = temporary.resolve("legacy-tes3-split.bsa");
    Result tes3Packed =
        run(
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            source.getParent().toString(),
            tes3Split.toString(),
            "-tes3",
            "-split:-1");
    assertEquals(0, tes3Packed.status(), tes3Packed.output() + tes3Packed.error());
    assertEquals(
        2, tes3Packed.output().lines().filter(line -> line.startsWith("Archive part:")).count());
    assertTrue(Files.isRegularFile(tes3Split));
    assertTrue(Files.isRegularFile(temporary.resolve("legacy-tes3-split2.bsa")));
  }

  /** Appends one switch without changing the reusable command operands. */
  private static String[] append(String[] arguments, String option) {
    String[] result = java.util.Arrays.copyOf(arguments, arguments.length + 1);
    result[arguments.length] = option;
    return result;
  }

  /** Returns the semantic CLI records after replacing only the archive path operand. */
  private static String normalizedArchiveObservation(String output, Path archive) {
    return output.replace(archive.toAbsolutePath().normalize().toString(), "<archive>");
  }

  /** Keeps CLI-owned diagnostics while ignoring warnings written by the Java runtime itself. */
  private static List<String> structuredDiagnostics(String stderr) {
    return stderr
        .lines()
        .filter(line -> line.startsWith("Warning: [") || line.startsWith("Error: ["))
        .toList();
  }

  /** Supplies a small valid DXT1 source with distinct payload bytes for worker comparisons. */
  private static byte[] workerDdsFixture(int marker) {
    var texture = java.nio.ByteBuffer.allocate(160).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    texture
        .putInt(0, 0x20534444)
        .putInt(4, 124)
        .putInt(12, 7)
        .putInt(16, 5)
        .putInt(28, 1)
        .putInt(76, 32)
        .putInt(80, 4)
        .putInt(84, 0x31545844);
    for (int index = 128; index < texture.capacity(); index++) {
      texture.put(index, (byte) (index + marker));
    }
    return texture.array();
  }

  /** One selected writable family and its valid compression and source type. */
  private record WorkerCase(String selector, String codec, boolean dds) {}

  /** Executes the CLI in-process against BethesdaArchives.standard() with a detached console. */
  private Result run(String... arguments) {
    return CliTestRunner.run(arguments);
  }

  /** Launches the packaged modular entry point from the Gradle JARs and captures UTF-8 stdio. */
  private Result runPackagedJar(String... arguments) throws Exception {
    List<String> command = new ArrayList<>();
    String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
    command.add(Path.of(System.getProperty("java.home"), "bin", executable).toString());
    String cliJar = System.getProperty("jbsa.cli.jar");
    String modulePath;
    if (cliJar == null) {
      if (System.getProperty("os.name").startsWith("Windows")) command.add("-Xrs");
      command.add(
          "--enable-native-access=io.github.evildarkarchon.jbsa.cli,io.github.evildarkarchon.jbsa");
      modulePath =
          Path.of("target/classes").toAbsolutePath()
              + java.io.File.pathSeparator
              + Path.of("../jbsa/target/classes").toAbsolutePath();
    } else {
      int argumentCount = Integer.parseInt(System.getProperty("jbsa.cli.jvmArgument.count"));
      for (int index = 0; index < argumentCount; index++) {
        command.add(System.getProperty("jbsa.cli.jvmArgument." + index));
      }
      modulePath =
          Path.of(cliJar).toAbsolutePath()
              + java.io.File.pathSeparator
              + Path.of(System.getProperty("jbsa.library.jar")).toAbsolutePath()
              + java.io.File.pathSeparator
              + System.getProperty("jbsa.cli.runtimeClasspath");
    }
    command.add("--module-path");
    command.add(modulePath);
    command.add("--module");
    command.add("io.github.evildarkarchon.jbsa.cli/io.github.evildarkarchon.jbsa.cli.Main");
    command.addAll(List.of(arguments));
    Path output = Files.createTempFile(temporary, "stdout", ".txt");
    Path error = Files.createTempFile(temporary, "stderr", ".txt");
    Process process =
        new ProcessBuilder(command)
            .redirectOutput(output.toFile())
            .redirectError(error.toFile())
            .start();
    try {
      assertTrue(process.waitFor(30, TimeUnit.SECONDS), "CLI must settle");
      return new Result(
          process.exitValue(),
          Files.readString(output, StandardCharsets.UTF_8),
          Files.readString(error, StandardCharsets.UTF_8));
    } finally {
      if (process.isAlive()) {
        process.destroyForcibly();
      }
    }
  }

  /** One committed decode-only CLI vector and its expected extracted payload suffix. */
  private record DecodeFixture(
      int version, String subtype, Path source, String entry, byte[] payload) {}
}
