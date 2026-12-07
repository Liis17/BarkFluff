using System;
using Microsoft.EntityFrameworkCore.Migrations;

#nullable disable

namespace BarkFluff.Messages.Persistence.Migrations
{
    /// <inheritdoc />
    public partial class AddPersistentMessageChunks : Migration
    {
        /// <inheritdoc />
        protected override void Up(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.AddColumn<long>(
                name: "HistoryRevision",
                table: "Messages",
                type: "bigint",
                nullable: false,
                defaultValue: 0L);

            migrationBuilder.AddColumn<long>(
                name: "ServerSequence",
                table: "Messages",
                type: "bigint",
                nullable: false,
                defaultValue: 0L);

            migrationBuilder.AddColumn<long>(
                name: "HistoryRevision",
                table: "EncryptedMessages",
                type: "bigint",
                nullable: false,
                defaultValue: 0L);

            migrationBuilder.AddColumn<long>(
                name: "ServerSequence",
                table: "EncryptedMessages",
                type: "bigint",
                nullable: false,
                defaultValue: 0L);

            migrationBuilder.CreateTable(
                name: "MessageChunkHashes",
                columns: table => new
                {
                    ChatId = table.Column<Guid>(type: "uuid", nullable: false),
                    ChatType = table.Column<int>(type: "integer", nullable: false),
                    ChunkId = table.Column<long>(type: "bigint", nullable: false),
                    Hash = table.Column<string>(type: "character varying(64)", maxLength: 64, nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_MessageChunkHashes", x => new { x.ChatId, x.ChatType, x.ChunkId });
                });

            migrationBuilder.CreateTable(
                name: "MessageHistoryStates",
                columns: table => new
                {
                    ChatId = table.Column<Guid>(type: "uuid", nullable: false),
                    ChatType = table.Column<int>(type: "integer", nullable: false),
                    ScopeId = table.Column<Guid>(type: "uuid", nullable: false),
                    LastSequence = table.Column<long>(type: "bigint", nullable: false),
                    Revision = table.Column<long>(type: "bigint", nullable: false)
                },
                constraints: table =>
                {
                    table.PrimaryKey("PK_MessageHistoryStates", x => new { x.ChatId, x.ChatType });
                });

            // Legacy rows have no arrival sequence. Preserve their existing deterministic
            // chronological order, including deleted slots; subsequent arrivals append at commit.
            migrationBuilder.Sql("""
                WITH ordered AS (
                    SELECT "Id", row_number() OVER (PARTITION BY "ChatId" ORDER BY "SentAt", "Id") AS sequence
                    FROM "Messages"
                )
                UPDATE "Messages" AS message SET "ServerSequence" = ordered.sequence, "HistoryRevision" = 1
                FROM ordered WHERE message."Id" = ordered."Id";
                WITH ordered AS (
                    SELECT "Id", row_number() OVER (PARTITION BY "ChatId" ORDER BY "SentAt", "Id") AS sequence
                    FROM "EncryptedMessages"
                )
                UPDATE "EncryptedMessages" AS message SET "ServerSequence" = ordered.sequence, "HistoryRevision" = 1
                FROM ordered WHERE message."Id" = ordered."Id";

                INSERT INTO "MessageHistoryStates" ("ChatId", "ChatType", "ScopeId", "LastSequence", "Revision")
                SELECT "Id", "Type", gen_random_uuid(), 0, 0 FROM "Chats" WHERE "Type" IN (0, 1);
                INSERT INTO "MessageHistoryStates" ("ChatId", "ChatType", "ScopeId", "LastSequence", "Revision")
                SELECT "ChatId", 0, gen_random_uuid(), MAX("ServerSequence"), 1 FROM "Messages" GROUP BY "ChatId"
                UNION ALL
                SELECT "ChatId", 1, gen_random_uuid(), MAX("ServerSequence"), 1 FROM "EncryptedMessages" GROUP BY "ChatId"
                ON CONFLICT ("ChatId", "ChatType") DO UPDATE
                    SET "LastSequence" = EXCLUDED."LastSequence", "Revision" = EXCLUDED."Revision";
                """);

            migrationBuilder.CreateIndex(
                name: "IX_Messages_ChatId_ServerSequence",
                table: "Messages",
                columns: new[] { "ChatId", "ServerSequence" },
                unique: true);

            migrationBuilder.CreateIndex(
                name: "IX_EncryptedMessages_ChatId_ServerSequence",
                table: "EncryptedMessages",
                columns: new[] { "ChatId", "ServerSequence" },
                unique: true);
        }

        /// <inheritdoc />
        protected override void Down(MigrationBuilder migrationBuilder)
        {
            migrationBuilder.DropTable(
                name: "MessageChunkHashes");

            migrationBuilder.DropTable(
                name: "MessageHistoryStates");

            migrationBuilder.DropIndex(
                name: "IX_Messages_ChatId_ServerSequence",
                table: "Messages");

            migrationBuilder.DropIndex(
                name: "IX_EncryptedMessages_ChatId_ServerSequence",
                table: "EncryptedMessages");

            migrationBuilder.DropColumn(
                name: "HistoryRevision",
                table: "Messages");

            migrationBuilder.DropColumn(
                name: "ServerSequence",
                table: "Messages");

            migrationBuilder.DropColumn(
                name: "HistoryRevision",
                table: "EncryptedMessages");

            migrationBuilder.DropColumn(
                name: "ServerSequence",
                table: "EncryptedMessages");
        }
    }
}
