import AppAppCore
import AppAppRuntime
import SwiftUI
import WebKit

/// Standalone runtime: the subapp page under a compact App² bar (close, name, reload). The page
/// owns all layout below the bar; system insets are published as `--app-inset-*`.
struct RuntimeScreen: View {
    @EnvironmentObject var model: AppModel
    @Environment(\.dismiss) private var dismiss
    let record: SubappRecord
    @State private var controller: RuntimeController?
    @State private var editing = false

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Button { dismiss() } label: { Image(systemName: "xmark").font(.body.weight(.semibold)).frame(width: 44, height: 44) }
                    .accessibilityIdentifier("runtime_close")
                Text(SubappMetadata.load(workspace: record.workspace).name).font(.headline).lineLimit(1)
                Spacer()
                Button { editing = true } label: { Image(systemName: "chevron.left.forwardslash.chevron.right").frame(width: 44, height: 44) }
                    .accessibilityIdentifier("runtime_edit")
                Button { controller?.session?.reload() } label: { Image(systemName: "arrow.clockwise").frame(width: 44, height: 44) }
                    .accessibilityIdentifier("runtime_reload")
            }
            .padding(.horizontal, 6)
            .background(.bar)
            RuntimeContainer(record: record, controller: $controller)
                .ignoresSafeArea(edges: [.bottom, .horizontal])
        }
        .fullScreenCover(isPresented: $editing, onDismiss: { controller?.session?.reload() }) { EditorView(record: record) }
    }
}

struct RuntimeContainer: UIViewControllerRepresentable {
    @EnvironmentObject var model: AppModel
    let record: SubappRecord
    @Binding var controller: RuntimeController?

    func makeUIViewController(context: Context) -> RuntimeController {
        let created = RuntimeController(record: record, model: model)
        DispatchQueue.main.async { controller = created }
        return created
    }

    func updateUIViewController(_ controller: RuntimeController, context: Context) {}
    static func dismantleUIViewController(_ controller: RuntimeController, coordinator: ()) { controller.close() }
}
