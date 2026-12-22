//
//  SettingsView.swift
//  Barkfluff
//
//  Окно настроек macOS (верхнее меню → Settings…). По составу совпадает
//  с сайдбаром профиля: одни и те же категории и одни и те же экраны.
//

import SwiftUI

struct SettingsView: View {
    @State private var selection: SettingsCategory? = .general

    var body: some View {
        NavigationSplitView {
            List(selection: $selection) {
                SettingsRows()
            }
            .listStyle(.sidebar)
            .navigationTitle("navigation.title.settings")
            .navigationSplitViewColumnWidth(min: 200, ideal: 224, max: 280)
        } detail: {
            SettingsCategoryView(category: selection ?? .general)
        }
        .frame(minWidth: 760, idealWidth: 880, minHeight: 520, idealHeight: 600)
    }
}

struct SettingsRows: View {
    var body: some View {
        ForEach(SettingsCategory.allCases) { category in
            Label(category.title, systemImage: category.icon)
                .labelStyle(.titleAndIcon)
                .padding(.vertical, 3)
                .tag(category)
        }
    }
}

#Preview {
    SettingsView()
        .environment(DependencyContainer())
        .environment(AppCoordinator())
}
