/// How a `saveAs` ended when Android closed the app behind the system file
/// picker, as returned by `FileSaver.retrieveLostSave`.
sealed class LostSave {
  const LostSave({required this.fileName});

  /// The file name that was suggested to the picker, extension included. The
  /// user may have changed it there.
  final String fileName;
}

/// The whole file is in the document the user chose.
final class LostSaveCompleted extends LostSave {
  const LostSaveCompleted({required super.fileName, required this.path});

  /// What the lost `saveAs` call would have returned: the document's
  /// `content://` URI.
  final String path;
}

/// The user closed the picker, so there is no file.
final class LostSaveCancelled extends LostSave {
  const LostSaveCancelled({required super.fileName});
}

/// The file was not saved. The document the picker made is deleted, so no
/// empty or partial file is left.
final class LostSaveFailed extends LostSave {
  const LostSaveFailed({required super.fileName, required this.reason});

  final LostSaveFailure reason;
}

/// Why a lost save failed.
enum LostSaveFailure {
  /// The device or the storage provider ran out of room.
  noSpace,

  /// The storage provider refused the write.
  permissionDenied,

  /// The copy waiting to be written was gone, for example because Android
  /// cleared the app's cache.
  sourceMissing,

  /// The picker never answered, for example because the user swiped the app
  /// away. Nothing was written.
  interrupted,

  /// Any other write failure.
  writeFailed,
}
