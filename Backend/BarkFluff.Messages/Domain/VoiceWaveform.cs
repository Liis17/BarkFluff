namespace BarkFluff.Messages.Domain;

internal static class VoiceWaveform
{
    // 100 × 5 бит LSB-first. Последние четыре бита не используются.
    public static bool IsValid(ReadOnlySpan<byte> bytes) =>
        bytes.Length == 63 && (bytes[^1] & 0xf0) == 0;

    public static byte[]? FromSnapshot(MessageAttachmentType type, ReadOnlySpan<byte> bytes) =>
        type == MessageAttachmentType.Voice && IsValid(bytes) ? bytes.ToArray() : null;

    public static void PreserveOnEdit(List<MessageAttachment> existing, List<MessageAttachment> replacements)
    {
        foreach (var file in replacements)
        {
            if (file.Type != MessageAttachmentType.Voice || file.VoiceWaveform != null ||
                !Guid.TryParse(file.FileId, out var fileId))
                continue;

            file.VoiceWaveform = existing.FirstOrDefault(a =>
                a.Type == MessageAttachmentType.Voice &&
                string.Equals(a.OriginServer, file.OriginServer, StringComparison.OrdinalIgnoreCase) &&
                Guid.TryParse(a.FileId, out var id) && id == fileId)?.VoiceWaveform;
        }
    }
}
