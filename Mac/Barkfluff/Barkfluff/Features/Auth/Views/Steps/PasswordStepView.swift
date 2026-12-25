//
//  PasswordStepView.swift
//  Barkfluff
//
//  Шаг 5: Установка пароля (КРИТИЧНЫЙ шаг)
//

import SwiftUI
import BFCore

/// Шаг регистрации: установка пароля
struct PasswordStepView: View {
    @Bindable var data: RegistrationData
    let authService: AuthServiceProtocol

    @State private var showPassword = false
    @State private var validationError: LocalizedStringResource?
    @State private var isSaving = false
    @FocusState private var isFieldFocused: Bool

    var passwordResult: PasswordValidationResult {
        PasswordValidator.validate(data.password)
    }

    var passwordsMatch: Bool {
        !data.confirmPassword.isEmpty && data.password == data.confirmPassword
    }

    var isValid: Bool {
        passwordResult.isValid && passwordsMatch
    }

    var body: some View {
        VStack(spacing: Theme.Spacing.lg) {
            // Иконка
            Image(systemName: "lock.circle.fill")
                .font(.system(size: 60))
                .foregroundStyle(Color.accentColor)

            // Поля ввода в контейнере
            VStack(alignment: .leading, spacing: Theme.Spacing.md) {
                // Пароль
                VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                    HStack(spacing: 8) {
                        Group {
                            if showPassword {
                                TextField("auth.register.step.password.placeholder", text: $data.password)
                            } else {
                                SecureField("auth.register.step.password.placeholder", text: $data.password)
                            }
                        }
                        .textFieldStyle(.roundedBorder)
                        .focused($isFieldFocused)

                        Button(action: { showPassword.toggle() }) {
                            Image(systemName: showPassword ? "eye.slash" : "eye")
                                .foregroundStyle(.secondary)
                        }
                        .buttonStyle(.plain)
                        .frame(width: 20)
                    }

                    // Индикатор силы пароля
                    if !data.password.isEmpty {
                        PasswordStrengthView(
                            strength: passwordResult.strength,
                            score: passwordResult.score
                        )
                    }
                }

                // Подтверждение пароля
                VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                    SecureField("auth.register.step.password.confirm.placeholder", text: $data.confirmPassword)
                        .textFieldStyle(.roundedBorder)
                        .focused($isFieldFocused)
                        .padding(.trailing, 28) // Место под кнопку видимости в первой строке

                    if !data.confirmPassword.isEmpty {
                        HStack(spacing: Theme.Spacing.xs) {
                            Image(systemName: passwordsMatch ? "checkmark.circle.fill" : "xmark.circle.fill")
                                .foregroundStyle(passwordsMatch ? .green : .red)
                            Text(passwordsMatch ? "auth.register.step.password.match" : "auth.register.step.password.mismatch")
                                .font(.caption)
                                .foregroundStyle(passwordsMatch ? .green : .red)
                        }
                    }
                }

                // Требования к паролю
                if !data.password.isEmpty {
                    PasswordRequirementsView(password: data.password)
                        .padding(.top, Theme.Spacing.sm)
                }

                // Ошибка
                if let error = validationError {
                    ErrorBannerView(message: error)
                }
            }
            .frame(maxWidth: 320)
        }
        .padding(Theme.Spacing.xl)
        .frame(maxWidth: 368)
        .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 20))
        .padding(Theme.Spacing.md)
        .onDisappear {
            isFieldFocused = false
        }
    }

    /// Сохраняет пароль на сервере
    func savePassword() async -> Bool {
        guard isValid else { return false }

        isSaving = true
        defer { isSaving = false }

        do {
            try await authService.setPassword(password: data.password)
            return true
        } catch {
            validationError = LocalizedStringResource(stringLiteral: error.localizedDescription)
            return false
        }
    }
}

#Preview {
    PasswordStepView(data: RegistrationData(), authService: DependencyContainer().authService)
        .padding()
}
