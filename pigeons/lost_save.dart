// Android only, so the other platforms have nothing to implement: how a saveAs
// ended when Android closed the app behind the system file picker.
import 'package:pigeon/pigeon.dart';

@ConfigurePigeon(
  PigeonOptions(
    dartOut: 'lib/src/lost_save.g.dart',
    kotlinOut:
        'android/src/main/kotlin/com/incrediblezayed/file_saver/LostSave.g.kt',
    kotlinOptions: KotlinOptions(
      package: 'com.incrediblezayed.file_saver',
      // FlutterError comes with Messages.g.kt.
      includeErrorClass: false,
    ),
  ),
)
enum SaveEnd {
  /// Every byte is in the chosen document.
  saved,

  /// The user closed the picker; no document was made.
  cancelled,

  /// The device or the storage provider ran out of room.
  noSpace,

  /// The storage provider refused the write.
  permissionDenied,

  /// The copy waiting to be written was gone.
  sourceMissing,

  /// The picker never answered; nothing was written.
  interrupted,

  /// Any other write failure.
  writeFailed,
}

class LostSaveMessage {
  LostSaveMessage({required this.fileName, required this.end, this.uri});

  /// The name suggested to the picker.
  String fileName;
  SaveEnd end;

  /// The document's content URI, set when [end] is saved.
  String? uri;
}

@HostApi()
abstract class LostSaveHostApi {
  /// The outcome of a saveAs whose app was closed behind the picker, once.
  @async
  LostSaveMessage? retrieveLostSave();
}
