import AppAppCore
import AppKit
import AppAppRuntime
import Foundation
import WebKit

// Development harness: drives the same library and WebKit runtime code as the iPhone app from a
// Mac terminal, for cross-platform checks such as the Android ZIP round trip.
//
//   appapp-harness import <library> <zip>              -> prints the new app ID
//   appapp-harness export <library> <id> <zip>         -> writes every workspace file except app.log
//   appapp-harness run    <library> <id> <expression>  -> loads the app, awaits the JS expression, prints it
//   appapp-harness list   <library>

func fail(_ message: String) -> Never {
    FileHandle.standardError.write(Data((message + "\n").utf8))
    exit(1)
}

let args = CommandLine.arguments
guard args.count >= 3 else { fail("usage: appapp-harness import|export|run|list <library> ...") }
let libraryRoot = URL(fileURLWithPath: args[2])
let repository = SubappRepository(root: libraryRoot.appendingPathComponent("subapps"), starterTemplate: nil)
let grants = SubappGrants(file: libraryRoot.appendingPathComponent("grants.json"))

do {
    switch args[1] {
    case "list":
        for record in try repository.ensureInitialized(seedStarter: false) {
            print(record.id, SubappMetadata.load(workspace: record.workspace).name)
        }
    case "import":
        guard args.count == 4 else { fail("import <library> <zip>") }
        _ = try repository.ensureInitialized(seedStarter: false)
        print(try repository.importZip(URL(fileURLWithPath: args[3])).id)
    case "export":
        guard args.count == 5, let record = repository.resolve(args[3]) else { fail("export <library> <id> <zip>") }
        let files = WorkspaceFiles.regularFiles(record.workspace).map(\.relativePath).filter { $0 != "app.log" }
        try WorkspacePackage.export(workspace: record.workspace, selected: files, to: URL(fileURLWithPath: args[4]))
        print(files.joined(separator: "\n"))
    case "run":
        guard args.count == 5, let record = repository.resolve(args[3]) else { fail("run <library> <id> <expression>") }
        let expression = args[4]
        Task { @MainActor in
            let session = RuntimeSession(record: record, grants: grants, notifications: nil, storageDirectory: libraryRoot,
                                         mirrorLog: { FileHandle.standardError.write(Data(("log: " + $0 + "\n").utf8)) })
            _ = await session.makeWebView()
            session.onPageFinished = { session in
                Task { @MainActor in
                    try? await Task.sleep(nanoseconds: 1_500_000_000) // module scripts finish booting
                    do {
                        let value = try await session.evaluateAsync(expression)
                        session.log.flush()
                        if let value, JSONSerialization.isValidJSONObject(value) || value is String || value is NSNumber {
                            print(JSON.string(value) ?? String(describing: value))
                        } else {
                            print(String(describing: value))
                        }
                        exit(0)
                    } catch { fail("script failed: \(error)") }
                }
            }
            session.load()
            DispatchQueue.main.asyncAfter(deadline: .now() + 30) { fail("timed out") }
        }
        let application = NSApplication.shared
        application.setActivationPolicy(.prohibited)
        application.run()
    default:
        fail("unknown command \(args[1])")
    }
} catch {
    fail("error: \(error)")
}
