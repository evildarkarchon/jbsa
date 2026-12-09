package io.github.evildarkarchon.jbsa;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Portable test helpers for provoking and verifying directory-listing and file-read access denials
 * on both Windows (NTFS ACLs) and POSIX hosts (mode {@code 000}).
 */
public final class TestFilePermissions {
  private TestFilePermissions() {}

  /** Returns whether the current process is prevented from listing {@code directory}. */
  public static boolean isListingDenied(Path directory) {
    try (var listing = Files.newDirectoryStream(directory)) {
      listing.iterator().hasNext();
      return false;
    } catch (IOException expected) {
      return true;
    }
  }

  /** Returns whether the current process is prevented from reading {@code file}. */
  public static boolean isReadDenied(Path file) {
    try (var input = Files.newInputStream(file)) {
      input.read();
      return false;
    } catch (IOException expected) {
      return true;
    }
  }

  /**
   * Denies listing {@code directory} until the returned action runs: an ACL deny entry for the
   * current user on Windows, or no permissions at all on a POSIX host.
   */
  public static Runnable denyListing(Path directory) throws IOException {
    return denyPermission(directory, AclEntryPermission.LIST_DIRECTORY);
  }

  /**
   * Denies reading {@code file} until the returned action runs: an ACL deny entry for the current
   * user on Windows, or no permissions at all on a POSIX host.
   */
  public static Runnable denyRead(Path file) throws IOException {
    return denyPermission(file, AclEntryPermission.READ_DATA);
  }

  private static Runnable denyPermission(Path path, AclEntryPermission windowsPermission)
      throws IOException {
    var posix =
        Files.getFileStore(path).supportsFileAttributeView("posix")
            ? Files.getPosixFilePermissions(path)
            : null;
    if (posix != null) {
      Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("---------"));
      return () -> {
        try {
          Files.setPosixFilePermissions(path, posix);
        } catch (IOException failure) {
          throw new UncheckedIOException(failure);
        }
      };
    }
    AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class);
    UserPrincipal user =
        path.getFileSystem()
            .getUserPrincipalLookupService()
            .lookupPrincipalByName(System.getProperty("user.name"));
    List<AclEntry> original = view.getAcl();
    List<AclEntry> denied = new ArrayList<>();
    denied.add(
        AclEntry.newBuilder()
            .setType(AclEntryType.DENY)
            .setPrincipal(user)
            .setPermissions(Set.of(windowsPermission))
            .build());
    denied.addAll(original);
    view.setAcl(denied);
    return () -> {
      try {
        view.setAcl(original);
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
    };
  }
}
