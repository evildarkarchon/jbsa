package io.github.evildarkarchon.jbsa.cli;

import io.github.evildarkarchon.jbsa.ArchiveFamily;
import io.github.evildarkarchon.jbsa.CompatibilityProfile;
import io.github.evildarkarchon.jbsa.FlagSelection;
import io.github.evildarkarchon.jbsa.PackOptions;
import io.github.evildarkarchon.jbsa.PackSource;
import io.github.evildarkarchon.jbsa.TargetPolicy;
import io.github.evildarkarchon.jbsa.WorkerSelection;
import java.math.BigInteger;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Parsed presentation choices; discovery and archive semantics belong exclusively to the library.
 */
record Invocation(
    String operation,
    Path archive,
    Path destination,
    List<PackSource> sources,
    Optional<CompatibilityProfile> profile,
    TargetPolicy targetPolicy,
    WorkerSelection workers,
    PackOptions packOptions,
    ArchiveFamily family,
    String familySelector,
    boolean list,
    boolean dump,
    boolean noProgress) {

  /** Outcome of CLI syntax parsing, carrying any recognized profile even on invalid syntax. */
  sealed interface Result permits Result.Parsed, Result.Invalid {
    /** Returns the compatibility profile recognized at position zero, if any. */
    Optional<CompatibilityProfile> profile();

    /** Valid parsed invocation ready for CLI execution. */
    record Parsed(Invocation invocation) implements Result {
      public Parsed {
        Objects.requireNonNull(invocation, "invocation");
      }

      @Override
      public Optional<CompatibilityProfile> profile() {
        return invocation.profile();
      }
    }

    /** Invalid CLI syntax with the profile recognized at position zero, if any. */
    record Invalid(Optional<CompatibilityProfile> profile, String reason) implements Result {
      public Invalid {
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(reason, "reason");
      }
    }
  }

  private sealed interface Value<T> permits Value.Valid, Value.Error {
    record Valid<T>(T value) implements Value<T> {}

    record Error<T>(String reason) implements Value<T> {}
  }

  /** Parses implemented archive commands, rejecting invalid syntax before constructing paths. */
  static Result parse(String[] args) {
    Objects.requireNonNull(args, "args");
    if (args.length == 0) {
      return new Result.Parsed(administrative("help"));
    }
    String first = lower(args[0]);
    if (first.equals("--help") || first.equals("--version")) {
      if (args.length != 1) {
        return new Result.Invalid(Optional.empty(), "Administrative commands take no operands");
      }
      return new Result.Parsed(administrative(first.substring(2)));
    }
    int index = 0;
    Optional<CompatibilityProfile> profile = Optional.empty();
    if (first.startsWith("--compatibility-profile=")) {
      if (!first.equals("--compatibility-profile=bsarch-1.0/v1")) {
        return new Result.Invalid(Optional.empty(), "Unsupported profile");
      }
      profile = Optional.of(CompatibilityProfile.BSARCH_1_0_V1);
      index++;
    }
    if (index >= args.length || args[index].startsWith("-")) {
      return new Result.Invalid(profile, "Missing command or archive");
    }
    String operation = lower(args[index]);
    String archive;
    String destination = null;
    String[] sourceNames = new String[0];
    if (operation.equals("pack")) {
      if (index + 2 >= args.length) {
        return new Result.Invalid(profile, "Pack requires sources and archive");
      }
      String operand = args[++index];
      archive = args[++index];
      if (operand.startsWith("-") || archive.startsWith("-")) {
        return new Result.Invalid(profile, "Operands precede switches");
      }
      sourceNames = operand.split("\\+", -1);
      // Validate every component together: an empty one must not turn into the working directory.
      if (Arrays.stream(sourceNames).anyMatch(String::isEmpty)) {
        return new Result.Invalid(profile, "Empty pack source component");
      }
      index++;
    } else if (operation.equals("unpack")) {
      if (++index >= args.length || args[index].startsWith("-")) {
        return new Result.Invalid(profile, "Unpack requires an archive");
      }
      archive = args[index++];
      if (index < args.length && !args[index].startsWith("-")) {
        destination = args[index++];
      }
    } else {
      operation = "inspect";
      archive = args[index++];
    }
    boolean pack = operation.equals("pack");
    boolean mutation = pack || operation.equals("unpack");
    ArchiveFamily family = null;
    String familySelector = null;
    PackOptions.Compression compression = PackOptions.Compression.STORED;
    boolean familyDefaultCompression = false;
    FlagSelection archiveFlags = FlagSelection.AUTOMATIC;
    FlagSelection fileFlags = FlagSelection.AUTOMATIC;
    boolean list = false;
    boolean dump = false;
    boolean noProgress = false;
    boolean sharing = true;
    TargetPolicy target = profile.isPresent() ? TargetPolicy.REPLACE : TargetPolicy.FAIL;
    WorkerSelection workers = WorkerSelection.AUTOMATIC;
    PackOptions.Splitting splitting = new PackOptions.Splitting.FamilyDefault();
    List<String> masks = List.of();
    Set<String> seen = new HashSet<>();
    Set<String> operationSwitches =
        Set.of(
            "-z",
            "-af",
            "-ff",
            "-list",
            "-dump",
            "--replace",
            "--no-progress",
            "-share",
            "-mt",
            "-split",
            "-f");
    for (; index < args.length; index++) {
      String original = args[index];
      String option = lower(original);
      String key = option.split(":", 2)[0];
      // Unknown profile tail arguments are ignored on every occurrence, so they never enter seen.
      boolean recognized =
          operationSwitches.contains(key) || familyPriority(key) != Integer.MAX_VALUE;
      if (recognized && !seen.add(key)) {
        if (profile.isPresent()
            && (Set.of("-share", "-mt", "-split", "-f", "-af", "-ff", "-z").contains(key)
                || familyPriority(key) != Integer.MAX_VALUE)) {
          // The first value wins; repeating a family cannot change fixed profile priority.
          continue;
        }
        return new Result.Invalid(profile, "Duplicate switch: " + key);
      }
      switch (key) {
        case "-tes3",
            "-tes4",
            "-fo3",
            "-fnv",
            "-tes5",
            "-sse",
            "-fo4",
            "-fo4dds",
            "-sf1",
            "-sf1dds" -> {
          if (!pack || !option.equals(key) || (family != null && profile.isEmpty())) {
            return new Result.Invalid(profile, "Inapplicable or duplicate family");
          }
          // The explicit profile uses fixed family priority, independent of switch order.
          ArchiveFamily selected =
              switch (key) {
                case "-tes3" -> ArchiveFamily.TES3_BSA;
                case "-tes4" -> ArchiveFamily.TES4_BSA;
                case "-fo3", "-fnv", "-tes5" -> ArchiveFamily.FO3_FNV_SKYRIM_LE_BSA;
                case "-sse" -> ArchiveFamily.SSE_BSA;
                case "-fo4dds" -> ArchiveFamily.FO4_DDS_BA2;
                case "-sf1" -> ArchiveFamily.STARFIELD_GENERAL_BA2;
                case "-sf1dds" -> ArchiveFamily.STARFIELD_DDS_BA2;
                default -> ArchiveFamily.FO4_GENERAL_BA2;
              };
          if (familySelector == null
              || familyPriority(key) < familyPriority(lower(familySelector))) {
            family = selected;
            // The aliases share wire identity, but CLI observations retain the accepted spelling.
            familySelector = original;
          }
        }
        case "-z" -> {
          if (!pack
              || !(option.equals("-z")
                  || option.equals("-z:zlib")
                  || option.equals("-z:lz4")
                  || option.equals("-z:lz4f"))) {
            return new Result.Invalid(profile, "Unsupported codec");
          }
          familyDefaultCompression = option.equals("-z");
          compression =
              option.equals("-z:lz4f")
                  ? PackOptions.Compression.LZ4_FRAME
                  : option.equals("-z:lz4")
                      ? PackOptions.Compression.LZ4_RAW
                      : PackOptions.Compression.ZLIB;
        }
        case "-af", "-ff" -> {
          if (!pack) {
            return new Result.Invalid(profile, "Flags apply only to versioned BSA pack");
          }
          Value<FlagSelection> parsedFlags = flagValue(option, key, profile.isPresent());
          if (parsedFlags instanceof Value.Error<FlagSelection>(String reason)) {
            return new Result.Invalid(profile, reason);
          }
          FlagSelection flags = ((Value.Valid<FlagSelection>) parsedFlags).value();
          if (key.equals("-af")) archiveFlags = flags;
          else fileFlags = flags;
        }
        case "-list" -> {
          if (mutation || !option.equals(key)) {
            return new Result.Invalid(profile, "Inapplicable list");
          }
          list = true;
        }
        case "-dump" -> {
          if (mutation || !option.equals(key)) {
            return new Result.Invalid(profile, "Inapplicable dump");
          }
          dump = true;
        }
        case "--replace" -> {
          if (!mutation || !option.equals(key)) {
            return new Result.Invalid(profile, "Inapplicable replacement");
          }
          target = TargetPolicy.REPLACE;
        }
        case "--no-progress" -> {
          if (!mutation || !option.equals(key)) {
            return new Result.Invalid(profile, "Inapplicable progress option");
          }
          noProgress = true;
        }
        case "-share" -> {
          if (!pack) {
            return new Result.Invalid(profile, "Sharing applies only to pack");
          }
          Value<Boolean> parsedShare = booleanValue(option, key, profile.isPresent());
          if (parsedShare instanceof Value.Error<Boolean>(String reason)) {
            return new Result.Invalid(profile, reason);
          }
          sharing = ((Value.Valid<Boolean>) parsedShare).value();
        }
        case "-mt" -> {
          if (!mutation) {
            return new Result.Invalid(profile, "Workers apply only to mutations");
          }
          Value<Boolean> parsedWorkers = booleanValue(option, key, profile.isPresent());
          if (parsedWorkers instanceof Value.Error<Boolean>(String reason)) {
            return new Result.Invalid(profile, reason);
          }
          workers =
              ((Value.Valid<Boolean>) parsedWorkers).value()
                  ? WorkerSelection.AUTOMATIC
                  : new WorkerSelection.UpTo(1);
        }
        case "-split" -> {
          if (!pack) {
            return new Result.Invalid(profile, "Splitting applies only to pack");
          }
          Value<PackOptions.Splitting> parsedSplit = splitValue(option, profile.isPresent());
          if (parsedSplit instanceof Value.Error<PackOptions.Splitting>(String reason)) {
            return new Result.Invalid(profile, reason);
          }
          splitting = ((Value.Valid<PackOptions.Splitting>) parsedSplit).value();
        }
        case "-f" -> {
          if (!pack || original.length() <= 3 || original.charAt(2) != ':') {
            return new Result.Invalid(profile, "Missing inclusion masks");
          }
          masks = List.of(original.substring(3).split(",", -1));
          if (masks.stream().anyMatch(String::isEmpty)) {
            return new Result.Invalid(profile, "Empty inclusion mask");
          }
        }
        default -> {
          // Profiles cannot activate safety options at another position.
          if (profile.isEmpty()
              || option.equals("--help")
              || option.equals("--version")
              || option.startsWith("--compatibility-profile")
              || key.equals("-z")
              || key.equals("-af")
              || key.equals("-ff")) {
            return new Result.Invalid(profile, "Unsupported or inapplicable switch: " + original);
          }
        }
      }
    }
    if (pack && family == null) {
      return new Result.Invalid(profile, "Pack requires one supported family selector");
    }
    if (familyDefaultCompression && family == ArchiveFamily.SSE_BSA)
      compression = PackOptions.Compression.LZ4_FRAME;
    if (familyDefaultCompression && family == ArchiveFamily.STARFIELD_DDS_BA2)
      compression = PackOptions.Compression.LZ4_RAW;
    if (seen.contains("-z")
        && !switch (family) {
          case SSE_BSA -> compression == PackOptions.Compression.LZ4_FRAME;
          case STARFIELD_GENERAL_BA2, STARFIELD_DDS_BA2 ->
              compression == PackOptions.Compression.ZLIB
                  || compression == PackOptions.Compression.LZ4_RAW;
          default -> compression == PackOptions.Compression.ZLIB;
        }) {
      return new Result.Invalid(profile, "Codec is not supported by the selected family");
    }
    if ((family == ArchiveFamily.FO4_GENERAL_BA2
            || family == ArchiveFamily.FO4_DDS_BA2
            || family == ArchiveFamily.STARFIELD_GENERAL_BA2
            || family == ArchiveFamily.STARFIELD_DDS_BA2)
        && (seen.contains("-af") || seen.contains("-ff"))) {
      return new Result.Invalid(profile, "BA2 does not accept BSA flag switches");
    }
    if (family == ArchiveFamily.TES3_BSA
        && (seen.contains("-z") || seen.contains("-af") || seen.contains("-ff"))) {
      return new Result.Invalid(profile, "TES3 does not accept compression or flag switches");
    }
    Path archivePath;
    Path destinationPath;
    List<PackSource> sources;
    try {
      archivePath = Path.of(archive);
      destinationPath =
          destination == null ? archivePath.toAbsolutePath().getParent() : Path.of(destination);
      sources =
          Arrays.stream(sourceNames)
              .<PackSource>map(name -> new PackSource.DetectedPath(Path.of(name)))
              .toList();
    } catch (InvalidPathException invalid) {
      return new Result.Invalid(profile, invalid.getMessage());
    }
    // The immutable compatibility bundle also prohibits unsafe stored DDS output.
    if (family == ArchiveFamily.FO4_DDS_BA2) compression = PackOptions.Compression.ZLIB;
    if (family == ArchiveFamily.STARFIELD_DDS_BA2
        && (!seen.contains("-z") || familyDefaultCompression))
      compression = PackOptions.Compression.LZ4_RAW;
    return new Result.Parsed(
        new Invocation(
            operation,
            archivePath,
            destinationPath,
            sources,
            profile,
            target,
            workers,
            new PackOptions(
                masks,
                compression,
                sharing,
                splitting,
                archiveFlags,
                fileFlags,
                Map.of(),
                profile.equals(Optional.of(CompatibilityProfile.BSARCH_1_0_V1))
                    ? PackOptions.UnusableSources.OMIT
                    : PackOptions.UnusableSources.FAIL),
            family,
            familySelector,
            list || dump,
            dump,
            noProgress));
  }

  /** Builds an operand-free administrative invocation. */
  private static Invocation administrative(String operation) {
    return new Invocation(
        operation,
        null,
        null,
        List.of(),
        Optional.empty(),
        TargetPolicy.FAIL,
        WorkerSelection.AUTOMATIC,
        PackOptions.standard(),
        null,
        null,
        false,
        false,
        true);
  }

  /** Returns the profile priority, or the last rank for a non-selector switch. */
  private static int familyPriority(String selector) {
    return switch (selector) {
      case "-tes3" -> 0;
      case "-tes4" -> 1;
      case "-fo3" -> 2;
      case "-fnv" -> 3;
      case "-tes5" -> 4;
      case "-sse" -> 5;
      case "-fo4" -> 6;
      case "-fo4dds" -> 7;
      case "-sf1" -> 8;
      case "-sf1dds" -> 9;
      default -> Integer.MAX_VALUE;
    };
  }

  /** Reads the two supported boolean spellings without folding any path operands. */
  private static Value<Boolean> booleanValue(String option, String key, boolean profile) {
    if (profile) {
      return new Value.Valid<>(!option.equals(key + ":no"));
    }
    if (!option.equals(key + ":yes") && !option.equals(key + ":no")) {
      return new Value.Error<>("Expected yes or no");
    }
    return new Value.Valid<>(option.endsWith(":yes"));
  }

  /**
   * Parses a complete unsigned hexadecimal override; profile zero retains legacy automatic
   * selection.
   */
  private static Value<FlagSelection> flagValue(String option, String key, boolean profile) {
    if (!option.startsWith(key + ":")) {
      return new Value.Error<>("Missing flag value");
    }
    String digits = option.substring(key.length() + 1);
    if (digits.startsWith("0x")) digits = digits.substring(2);
    if (!digits.matches("[0-9a-f]+")) {
      return new Value.Error<>("Flags require unsigned hexadecimal digits");
    }
    BigInteger value = new BigInteger(digits, 16);
    if (value.bitLength() > 32) {
      return new Value.Error<>("Flags exceed u32");
    }
    return new Value.Valid<>(
        profile && value.signum() == 0
            ? FlagSelection.AUTOMATIC
            : new FlagSelection.Explicit(value.longValue()));
  }

  /** Maps the explicit profile's legacy integer rules to public whole-entry splitting choices. */
  private static Value<PackOptions.Splitting> splitValue(String option, boolean profile) {
    if (!profile) {
      if (!option.matches("-split:[0-9]+")) {
        return new Value.Error<>("Split must be 0 through 8 GiB");
      }
      BigInteger number = new BigInteger(option.substring(7));
      if (number.compareTo(BigInteger.valueOf(8)) > 0) {
        return new Value.Error<>("Split must be 0 through 8 GiB");
      }
      return new Value.Valid<>(new PackOptions.Splitting.UpToBytes(number.longValue() << 30));
    }
    String value = option.length() > 7 ? option.substring(7) : "";
    if (value.isEmpty()) {
      return new Value.Valid<>(new PackOptions.Splitting.FamilyDefault());
    }
    if (!value.matches("[+-]?[0-9]+")) {
      return new Value.Valid<>(new PackOptions.Splitting.UpToBytes(0));
    }
    BigInteger number = new BigInteger(value);
    if (number.signum() < 0) {
      return new Value.Valid<>(new PackOptions.Splitting.LegacyPerEntry());
    }
    return new Value.Valid<>(
        new PackOptions.Splitting.UpToBytes(number.min(BigInteger.valueOf(8)).longValue() << 30));
  }

  private static String lower(String value) {
    return value.toLowerCase(Locale.ROOT);
  }
}
