// Keep the tag and output directory together. Selecting ui-preview must
// never enable a capture that writes to test/widget/goldens/.
enum UiCapture {
  reference('golden', 'goldens'),
  preview('ui-preview', '../../build/reports/ui-previews');

  const UiCapture(this.tag, this._directory);

  final String tag;
  final String _directory;

  String path(String file) => '$_directory/$file';
}

const useReviewFonts = bool.fromEnvironment('FUZEVPN_REVIEW_FONTS');
// The same switch controls font loading and the JSON reporter's test names.
const reviewFontSuffix = useReviewFonts ? ' [FUZEVPN_REVIEW_FONTS=true]' : '';
const uiCapture = useReviewFonts ? UiCapture.preview : UiCapture.reference;
