using Microsoft.EntityFrameworkCore.Migrations;

#nullable disable

namespace BarkFluff.Messages.Persistence.Migrations
{
    /// <inheritdoc />
    public partial class AddReplyQuotes : Migration
    {
        /// <inheritdoc />
        protected override void Up(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.AddColumn<int>(
                name: "ReplyQuoteOffset",
                table: "Messages",
                type: "integer",
                nullable: true);

            migrationBuilder.AddColumn<string>(
                name: "ReplyQuoteText",
                table: "Messages",
                type: "character varying(1024)",
                maxLength: 1024,
                nullable: true);

            migrationBuilder.AddColumn<int>(
                name: "ReplyQuoteOffset",
                table: "ChatDrafts",
                type: "integer",
                nullable: true);

            migrationBuilder.AddColumn<string>(
                name: "ReplyQuoteText",
                table: "ChatDrafts",
                type: "character varying(1024)",
                maxLength: 1024,
                nullable: true);
        }

        /// <inheritdoc />
        protected override void Down(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.DropColumn(
                name: "ReplyQuoteOffset",
                table: "Messages");

            migrationBuilder.DropColumn(
                name: "ReplyQuoteText",
                table: "Messages");

            migrationBuilder.DropColumn(
                name: "ReplyQuoteOffset",
                table: "ChatDrafts");

            migrationBuilder.DropColumn(
                name: "ReplyQuoteText",
                table: "ChatDrafts");
        }
    }
}
