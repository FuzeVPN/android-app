final RegExp _fields = RegExp(
  r'^[+-]?(\d{4,6})-?(\d\d)-?(\d\d)(?:[ T](\d\d)(?::?(\d\d)(?::?(\d\d))?)?)?',
);

/// [DateTime.tryParse] for a date received as text, null when it does not
/// exist: the SDK would move February 31 to March 3 and 24:00 to the next day.
DateTime? tryParseApiDate(String value) {
  final RegExpMatch? match = _fields.firstMatch(value);
  if (match == null) return null;
  int field(int group) => int.parse(match[group] ?? '0');
  final int month = field(2);
  final int day = field(3);
  if (month < 1 ||
      month > 12 ||
      day < 1 ||
      day > DateTime.utc(field(1), month + 1, 0).day ||
      field(4) > 23 ||
      field(5) > 59 ||
      // A leap second is a time of the day.
      field(6) > 60) {
    return null;
  }
  return DateTime.tryParse(value);
}
