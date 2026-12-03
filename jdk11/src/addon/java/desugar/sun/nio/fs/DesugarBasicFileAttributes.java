/*
 * Copyright (c) 2021 Google LLC
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.  Google designates this
 * particular file as subject to the "Classpath" exception as provided
 * by Google in the LICENSE file that accompanied this code.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 */

package desugar.sun.nio.fs;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.File;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;

class DesugarBasicFileAttributes implements BasicFileAttributes {

  private static final Impl IMPL = hasAndroidOs() ? new Api21Impl() : new Impl();

  private final FileTime lastModifiedTime;
  private final FileTime lastAccessTime;
  private final FileTime creationTime;

  private final boolean isRegularFile;
  private final boolean isDirectory;
  private final boolean isSymbolicLink;
  private final boolean isOther;

  private final long size;
  private final Object fileKey;

  /** Returns the file to access {@code path}, resolving a relative path against its user dir. */
  static File toFile(Path path) {
    // The empty path is the user dir itself, even if the user dir is a symbolic link.
    return path.toString().isEmpty()
        ? new File(path.toAbsolutePath().toString(), ".")
        : path.toAbsolutePath().toFile();
  }

  /**
   * Returns the attributes of {@code file}, following symbolic links if {@code followLinks}.
   *
   * @throws NoSuchFileException if the file does not exist, reported as {@code errorPath}
   */
  static DesugarBasicFileAttributes create(File file, boolean followLinks, String errorPath)
      throws IOException {
    return IMPL.create(file, followLinks, errorPath);
  }

  /**
   * Checks that {@code file} exists, following symbolic links if {@code followLinks}.
   *
   * @return whether {@code file} is a symbolic link, which is never the case when following links
   * @throws NoSuchFileException if the file does not exist, reported as {@code errorPath}
   */
  static boolean checkExists(File file, boolean followLinks, String errorPath) throws IOException {
    return IMPL.checkExists(file, followLinks, errorPath);
  }

  public DesugarBasicFileAttributes(
      FileTime lastModifiedTime,
      FileTime lastAccessTime,
      FileTime creationTime,
      boolean isRegularFile,
      boolean isDirectory,
      boolean isSymbolicLink,
      boolean isOther,
      long size,
      Object fileKey) {
    this.lastModifiedTime = lastModifiedTime;
    this.lastAccessTime = lastAccessTime;
    this.creationTime = creationTime;
    this.isRegularFile = isRegularFile;
    this.isDirectory = isDirectory;
    this.isSymbolicLink = isSymbolicLink;
    this.isOther = isOther;
    this.size = size;
    this.fileKey = fileKey;
  }

  @Override
  public FileTime lastModifiedTime() {
    return lastModifiedTime;
  }

  @Override
  public FileTime lastAccessTime() {
    return lastAccessTime;
  }

  @Override
  public FileTime creationTime() {
    return creationTime;
  }

  @Override
  public boolean isRegularFile() {
    return isRegularFile;
  }

  @Override
  public boolean isDirectory() {
    return isDirectory;
  }

  @Override
  public boolean isSymbolicLink() {
    return isSymbolicLink;
  }

  @Override
  public boolean isOther() {
    return isOther;
  }

  @Override
  public long size() {
    return size;
  }

  @Override
  public Object fileKey() {
    return fileKey;
  }

  private static boolean hasAndroidOs() {
    try {
      Class.forName("android.system.Os");
      return true;
    } catch (ClassNotFoundException e) {
      return false;
    }
  }

  /** Implementation based on {@code java.io.File}, used below API 21 and on host JVMs. */
  private static class Impl {

    DesugarBasicFileAttributes create(File file, boolean followLinks, String errorPath)
        throws IOException {
      boolean isSymbolicLink = checkExists(file, followLinks, errorPath);
      // The times and size of the symbolic link itself are not available.
      FileTime lastModifiedTime =
          FileTime.from(isSymbolicLink ? 0 : file.lastModified(), MILLISECONDS);
      boolean isRegularFile = !isSymbolicLink && file.isFile();
      boolean isDirectory = !isSymbolicLink && !isRegularFile && file.isDirectory();
      return new DesugarBasicFileAttributes(
          lastModifiedTime,
          lastModifiedTime,
          lastModifiedTime,
          isRegularFile,
          isDirectory,
          isSymbolicLink,
          !(isRegularFile || isDirectory || isSymbolicLink),
          isSymbolicLink ? 0 : file.length(),
          // TODO(b/192427790): Replace the file key with a UnixFileAttributes-like implementation,
          // i.e. a pair of Device Id (st_dev) and file serial number (st_ino), or find an
          // equivalent alternative way to distinguish unique files on a device.
          /* fileKey= */ file.hashCode());
    }

    boolean checkExists(File file, boolean followLinks, String errorPath) throws IOException {
      if (!followLinks && isSymlink(file)) {
        return true;
      }
      if (file.exists()) {
        return false;
      }
      // Like stat, fail with access denied if the closest existing ancestor is not searchable.
      for (File dir = file.getAbsoluteFile().getParentFile();
          dir != null;
          dir = dir.getParentFile()) {
        if (dir.exists()) {
          if (dir.isDirectory() && !dir.canExecute()) {
            throw new AccessDeniedException(errorPath);
          }
          break;
        }
      }
      throw new NoSuchFileException(errorPath);
    }

    private static boolean isSymlink(File file) throws IOException {
      File absoluteFile = file.getAbsoluteFile();
      File parent = absoluteFile.getParentFile();
      String name = absoluteFile.getName();
      if (file.getPath().isEmpty() || parent == null || name.equals(".") || name.equals("..")) {
        return false;
      }
      if (absoluteFile.exists()) {
        return isCanonicalElsewhere(parent, name);
      }
      // Like lstat, require search access to the parent.
      if (!parent.canExecute()) {
        return false;
      }
      // A broken or looping link cannot be stat'ed, but is listed in its readable parent.
      String[] names = parent.list();
      return names != null && Arrays.asList(names).contains(name);
    }

    private static boolean isCanonicalElsewhere(File parent, String name) throws IOException {
      File file = new File(parent.getCanonicalFile(), name);
      return !file.getCanonicalFile().equals(file);
    }
  }

  /**
   * Implementation based on {@code android.system.Os}, added in API 21. This class is only loaded
   * when {@code android.system.Os} is available.
   */
  private static final class Api21Impl extends Impl {

    @Override
    DesugarBasicFileAttributes create(File file, boolean followLinks, String errorPath)
        throws IOException {
      StructStat stat = stat(file, followLinks, errorPath);
      FileTime lastModifiedTime = FileTime.from(stat.st_mtime, SECONDS);
      boolean isRegularFile = OsConstants.S_ISREG(stat.st_mode);
      boolean isDirectory = OsConstants.S_ISDIR(stat.st_mode);
      boolean isSymbolicLink = OsConstants.S_ISLNK(stat.st_mode);
      return new DesugarBasicFileAttributes(
          lastModifiedTime,
          FileTime.from(stat.st_atime, SECONDS),
          lastModifiedTime,
          isRegularFile,
          isDirectory,
          isSymbolicLink,
          !(isRegularFile || isDirectory || isSymbolicLink),
          stat.st_size,
          /* fileKey= */ file.hashCode());
    }

    @Override
    boolean checkExists(File file, boolean followLinks, String errorPath) throws IOException {
      return OsConstants.S_ISLNK(stat(file, followLinks, errorPath).st_mode);
    }

    private static StructStat stat(File file, boolean followLinks, String errorPath)
        throws IOException {
      // Resolve a relative file against the user dir, like java.io.File.
      String path = file.getPath().isEmpty() ? "" : file.getAbsolutePath();
      try {
        return followLinks ? Os.stat(path) : Os.lstat(path);
      } catch (ErrnoException e) {
        FileSystemException exception;
        if (e.errno == OsConstants.ENOENT) {
          exception = new NoSuchFileException(errorPath);
        } else if (e.errno == OsConstants.EACCES) {
          exception = new AccessDeniedException(errorPath);
        } else {
          exception = new FileSystemException(errorPath, null, e.getMessage());
        }
        exception.initCause(e);
        throw exception;
      }
    }
  }
}
