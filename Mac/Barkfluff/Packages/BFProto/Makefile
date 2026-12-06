# Makefile для генерации Swift кода из .proto файлов
#
# Использование:
#   make generate    - сгенерировать Swift код
#   make clean       - удалить сгенерированные файлы

# Контракт берётся напрямую из Shared/BarkFluff.Proto, без копии в Mac/.
PROTO_DIR = ../../../../Shared/BarkFluff.Proto
OUT_DIR = Sources/BFProto/Generated

# Клиентские proto; серверные (federation, bots, settings_setup) клиенту не нужны.
PROTO_NAMES = shared beacon_api calls_api configuration_api developers_api fast_auth_api files_api \
	identity_api messages_api navigator_api onliner_api updates_api users_api
PROTO_FILES = $(addprefix $(PROTO_DIR)/,$(addsuffix .proto,$(PROTO_NAMES)))

.PHONY: generate clean

generate: $(OUT_DIR)
	@echo "Генерация Swift кода из proto файлов..."
	protoc \
		--proto_path=$(PROTO_DIR) \
		--swift_out=$(OUT_DIR) \
		--swift_opt=Visibility=Public \
		--grpc-swift_out=$(OUT_DIR) \
		--grpc-swift_opt=Visibility=Public,Client=true,Server=false \
		$(PROTO_FILES)
	@echo "Генерация завершена. Файлы в $(OUT_DIR)"

$(OUT_DIR):
	mkdir -p $(OUT_DIR)

clean:
	rm -rf $(OUT_DIR)/*.swift
	@echo "Сгенерированные файлы удалены"
