using System;
using Microsoft.EntityFrameworkCore.Migrations;
using Npgsql.EntityFrameworkCore.PostgreSQL.Metadata;

#nullable disable

namespace BarkFluff.Messages.Persistence.Migrations
{
    /// <inheritdoc />
    public partial class AddReliableChatPushPersistence : Migration
    {
        /// <inheritdoc />
        protected override void Up(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.CreateTable(
                name: "ReliableChatPushMessages",
                columns: table => new
                {
                    EventId = table.Column<Guid>(type: "uuid", nullable: false),
                    ChatId = table.Column<Guid>(type: "uuid", nullable: false),
                    MessageId = table.Column<long>(type: "bigint", nullable: false),
                    MessagePayload = table.Column<byte[]>(type: "bytea", nullable: false),
                    AttachmentCount = table.Column<int>(type: "integer", nullable: false),
                    PayloadRetained = table.Column<bool>(type: "boolean", nullable: false),
                    LocalOriginAtUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    EnqueuedAtUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_ReliableChatPushMessages", x => x.EventId);
                });

            migrationBuilder.CreateTable(
                name: "ReliableChatPushRecipients",
                columns: table => new
                {
                    Id = table.Column<long>(type: "bigint", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    EventId = table.Column<Guid>(type: "uuid", nullable: false),
                    UserId = table.Column<long>(type: "bigint", nullable: false),
                    Status = table.Column<int>(type: "integer", nullable: false),
                    Attempts = table.Column<int>(type: "integer", nullable: false),
                    NextAttemptAtUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: false),
                    LeaseUntilUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: true),
                    LeaseToken = table.Column<Guid>(type: "uuid", nullable: true),
                    LastErrorCode = table.Column<string>(type: "character varying(100)", maxLength: 100, nullable: true)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_ReliableChatPushRecipients", x => x.Id);
                    table.ForeignKey(
                        name: "FK_ReliableChatPushRecipients_ReliableChatPushMessages_EventId",
                        column: x => x.EventId,
                        principalTable: "ReliableChatPushMessages",
                        principalColumn: "EventId",
                        onDelete: ReferentialAction.Cascade);
                });

            migrationBuilder.CreateTable(
                name: "ReliableChatPushDevices",
                columns: table => new
                {
                    Id = table.Column<long>(type: "bigint", nullable: false)
                        .Annotation("Npgsql:ValueGenerationStrategy", NpgsqlValueGenerationStrategy.IdentityByDefaultColumn),
                    RecipientId = table.Column<long>(type: "bigint", nullable: false),
                    DeviceId = table.Column<Guid>(type: "uuid", nullable: false),
                    TokenFingerprint = table.Column<string>(type: "character varying(64)", maxLength: 64, nullable: false),
                    Status = table.Column<int>(type: "integer", nullable: false),
                    Attempts = table.Column<int>(type: "integer", nullable: false),
                    LastAttemptLeaseToken = table.Column<Guid>(type: "uuid", nullable: true),
                    NextAttemptAtUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: true),
                    LastAttemptAtUtc = table.Column<DateTime>(type: "timestamp with time zone", nullable: true),
                    LastErrorCode = table.Column<string>(type: "character varying(100)", maxLength: 100, nullable: true)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_ReliableChatPushDevices", x => x.Id);
                    table.ForeignKey(
                        name: "FK_ReliableChatPushDevices_ReliableChatPushRecipients_Recipien~",
                        column: x => x.RecipientId,
                        principalTable: "ReliableChatPushRecipients",
                        principalColumn: "Id",
                        onDelete: ReferentialAction.Cascade);
                });

            migrationBuilder.CreateIndex(
                name: "IX_ReliableChatPushDevices_RecipientId_DeviceId",
                table: "ReliableChatPushDevices",
                columns: new[] { "RecipientId", "DeviceId" },
                unique: true);

            migrationBuilder.CreateIndex(
                name: "IX_ReliableChatPushDevices_RecipientId_Status_NextAttemptAtUtc",
                table: "ReliableChatPushDevices",
                columns: new[] { "RecipientId", "Status", "NextAttemptAtUtc" });

            migrationBuilder.CreateIndex(
                name: "IX_ReliableChatPushMessages_ChatId_MessageId",
                table: "ReliableChatPushMessages",
                columns: new[] { "ChatId", "MessageId" },
                unique: true);

            migrationBuilder.CreateIndex(
                name: "IX_ReliableChatPushMessages_EnqueuedAtUtc",
                table: "ReliableChatPushMessages",
                column: "EnqueuedAtUtc");

            migrationBuilder.CreateIndex(
                name: "IX_ReliableChatPushMessages_LocalOriginAtUtc",
                table: "ReliableChatPushMessages",
                column: "LocalOriginAtUtc");

            migrationBuilder.CreateIndex(
                name: "IX_ReliableChatPushMessages_PayloadRetained_EnqueuedAtUtc",
                table: "ReliableChatPushMessages",
                columns: new[] { "PayloadRetained", "EnqueuedAtUtc" });

            migrationBuilder.CreateIndex(
                name: "IX_ReliableChatPushRecipients_EventId_UserId",
                table: "ReliableChatPushRecipients",
                columns: new[] { "EventId", "UserId" },
                unique: true);

            migrationBuilder.CreateIndex(
                name: "IX_ReliableChatPushRecipients_Status_NextAttemptAtUtc_LeaseUnt~",
                table: "ReliableChatPushRecipients",
                columns: new[] { "Status", "NextAttemptAtUtc", "LeaseUntilUtc" });
        }

        /// <inheritdoc />
        protected override void Down(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.DropTable(
                name: "ReliableChatPushDevices");

            migrationBuilder.DropTable(
                name: "ReliableChatPushRecipients");

            migrationBuilder.DropTable(
                name: "ReliableChatPushMessages");
        }
    }
}
