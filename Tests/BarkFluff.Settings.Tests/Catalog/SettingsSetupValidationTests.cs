using BarkFluff.Settings.Catalog;
using BarkFluff.Shared.Identity;

using Xunit;

namespace BarkFluff.Settings.Tests.Catalog;

public sealed class SettingsSetupValidationTests
{
    [Fact]
    public void Spki_hex_is_normalized_to_base64()
    {
        var entry = SettingsCatalog.Resolve(ServiceId.Federation, "Federation:TlsSpkiSha256");
        var hex = new string('a', 64);

        var result = SettingsSetupValidation.Validate(entry, hex);

        Assert.True(result.IsValid);
        Assert.Equal(Convert.ToBase64String(new byte[32].Select(_ => (byte)0xaa).ToArray()), result.Value);
    }

    [Theory]
    [InlineData("AccessKey")]
    [InlineData("SecretKey")]
    public void Storage_credentials_reject_empty_values(string key)
    {
        var entry = SettingsCatalog.Resolve(ServiceId.Files, $"S3Buckets:barkfluff-uploads:{key}");

        var result = SettingsSetupValidation.Validate(entry, " ");

        Assert.False(result.IsValid);
    }

    [Theory]
    [InlineData("", "")]
    [InlineData("  ", "")]
    [InlineData("https://status.example.com/", "https://status.example.com")]
    public void Status_endpoint_is_optional_https_origin(string raw, string expected)
    {
        var entry = SettingsCatalog.Resolve(ServiceId.Beacon, "ServerProps:StatusEndpoint");

        var result = SettingsSetupValidation.Validate(entry, raw);

        Assert.True(result.IsValid);
        Assert.Equal(expected, result.Value);
    }

    [Theory]
    [InlineData("status.example.com")]
    [InlineData("http://status.example.com")]
    [InlineData("https://status.example.com/page")]
    public void Status_endpoint_rejects_non_https_origin(string raw)
    {
        var entry = SettingsCatalog.Resolve(ServiceId.Beacon, "ServerProps:StatusEndpoint");

        Assert.False(SettingsSetupValidation.Validate(entry, raw).IsValid);
    }
}
