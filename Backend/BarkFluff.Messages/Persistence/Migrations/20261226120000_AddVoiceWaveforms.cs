using Microsoft.EntityFrameworkCore.Migrations;

#nullable disable

namespace BarkFluff.Messages.Persistence.Migrations
{
    /// <inheritdoc />
    public partial class AddVoiceWaveforms : Migration
    {
        /// <inheritdoc />
        protected override void Up(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.AddColumn<byte[]>(
                name: "VoiceWaveform",
                table: "ForwardedMessageAttachment",
                type: "bytea",
                nullable: true);

            migrationBuilder.AddColumn<byte[]>(
                name: "VoiceWaveform",
                table: "MessageAttachments",
                type: "bytea",
                nullable: true);
        }

        /// <inheritdoc />
        protected override void Down(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.DropColumn(
                name: "VoiceWaveform",
                table: "ForwardedMessageAttachment");

            migrationBuilder.DropColumn(
                name: "VoiceWaveform",
                table: "MessageAttachments");
        }
    }
}
