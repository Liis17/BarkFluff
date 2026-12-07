using Microsoft.EntityFrameworkCore.Migrations;

#nullable disable

namespace BarkFluff.Users.Persistence.Migrations
{
    /// <inheritdoc />
    public partial class AddPrivacyPermissions : Migration
    {
        /// <inheritdoc />
        protected override void Up(MigrationBuilder migrationBuilder)
        {
            // Разрешения приватности: кто может добавлять в групповые чаты, создавать приватный и секретный чат.
            // 0 = ALL: существующие пользователи сохраняют прежнее поведение.
            migrationBuilder.AddColumn<int>(
                name: "GroupInvitePermission",
                table: "Privacies",
                type: "integer",
                nullable: false,
                defaultValue: 0);

            migrationBuilder.AddColumn<int>(
                name: "PrivateChatPermission",
                table: "Privacies",
                type: "integer",
                nullable: false,
                defaultValue: 0);

            migrationBuilder.AddColumn<int>(
                name: "SecretChatPermission",
                table: "Privacies",
                type: "integer",
                nullable: false,
                defaultValue: 0);
        }

        /// <inheritdoc />
        protected override void Down(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.DropColumn(
                name: "GroupInvitePermission",
                table: "Privacies");

            migrationBuilder.DropColumn(
                name: "PrivateChatPermission",
                table: "Privacies");

            migrationBuilder.DropColumn(
                name: "SecretChatPermission",
                table: "Privacies");
        }
    }
}
