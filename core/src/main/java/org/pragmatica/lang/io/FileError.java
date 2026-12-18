package org.pragmatica.lang.io;

import java.nio.file.Path;

import org.pragmatica.lang.Cause;


/// Error types for file I/O operations.
public sealed interface FileError extends Cause {
    record ReadFailed(Path path, String detail) implements FileError {
        @Override
        public String clientMessage() {
            return "File read failed";
        }

        @Override
        public String message() {
            return "Failed to read " + path + ": " + detail;
        }
    }

    record WriteFailed(Path path, String detail) implements FileError {
        @Override
        public String clientMessage() {
            return "File write failed";
        }

        @Override
        public String message() {
            return "Failed to write " + path + ": " + detail;
        }
    }

    record DirectoryCreationFailed(Path path, String detail) implements FileError {
        @Override
        public String clientMessage() {
            return "Directory creation failed";
        }

        @Override
        public String message() {
            return "Failed to create directory " + path + ": " + detail;
        }
    }

    record DeleteFailed(Path path, String detail) implements FileError {
        @Override
        public String clientMessage() {
            return "File delete failed";
        }

        @Override
        public String message() {
            return "Failed to delete " + path + ": " + detail;
        }
    }

    record CopyFailed(Path sourcePath, Path targetPath, String detail) implements FileError {
        @Override
        public String clientMessage() {
            return "File copy failed";
        }

        @Override
        public String message() {
            return "Failed to copy " + sourcePath + " to " + targetPath + ": " + detail;
        }
    }

    record MoveFailed(Path sourcePath, Path targetPath, String detail) implements FileError {
        @Override
        public String clientMessage() {
            return "File move failed";
        }

        @Override
        public String message() {
            return "Failed to move " + sourcePath + " to " + targetPath + ": " + detail;
        }
    }

    record WalkFailed(Path path, String detail) implements FileError {
        @Override
        public String clientMessage() {
            return "Directory walk failed";
        }

        @Override
        public String message() {
            return "Failed to walk " + path + ": " + detail;
        }
    }

    record PermissionFailed(Path path, String detail) implements FileError {
        @Override
        public String clientMessage() {
            return "Setting file permissions failed";
        }

        @Override
        public String message() {
            return "Failed to set permissions on " + path + ": " + detail;
        }
    }

    record TempCreationFailed(String detail) implements FileError {
        @Override
        public String clientMessage() {
            return "Temporary file creation failed";
        }

        @Override
        public String message() {
            return "Failed to create temp file/directory: " + detail;
        }
    }

    record SizeFailed(Path path, String detail) implements FileError {
        @Override
        public String clientMessage() {
            return "File size lookup failed";
        }

        @Override
        public String message() {
            return "Failed to get size of " + path + ": " + detail;
        }
    }
}
