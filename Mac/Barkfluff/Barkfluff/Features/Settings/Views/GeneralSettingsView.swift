//
//  GeneralSettingsView.swift
//  Barkfluff
//
//  Общие настройки приложения.
//

import SwiftUI
import BFCore

struct GeneralSettingsView: View {
    @Environment(DependencyContainer.self) private var container

    @AppStorage(LastSeenFormat.preferenceKey) private var lastSeenFormat: LastSeenFormat = .relative

    var body: some View {
        @Bindable var appearance = container.appearanceSettings

        Form {
            Section("settings.general.appearance.section") {
                Picker("settings.general.theme.label", selection: $appearance.theme) {
                    ForEach(AppTheme.allCases) { theme in
                        Text(theme.titleKey).tag(theme)
                    }
                }
                .pickerStyle(.menu)
                Picker("settings.general.last_seen.label", selection: $lastSeenFormat) {
                    Text("settings.general.last_seen.relative").tag(LastSeenFormat.relative)
                    Text("settings.general.last_seen.absolute").tag(LastSeenFormat.absolute)
                }
                .pickerStyle(.menu)
            }
        }
        .formStyle(.grouped)
        .padding()
    }
}

#Preview {
    GeneralSettingsView()
        .environment(DependencyContainer())
}
