import SwiftUI

struct SearchScreen: View {
    @State private var text = ""

    var body: some View {
        let term = text.trimmingCharacters(in: .whitespacesAndNewlines)
        Group {
            if term.isEmpty {
                ContentUnavailableView(
                    "Search your library",
                    systemImage: "magnifyingglass",
                    description: Text("Find movies, shows and episodes across all libraries.")
                )
            } else {
                CatalogResults(fetch: { api in
                    try await Task.sleep(for: .milliseconds(300))
                    return try await api.search(term)
                }) { results in
                    if results.isEmpty {
                        ContentUnavailableView.search(text: term)
                            .containerRelativeFrame(.vertical)
                    } else {
                        PosterGrid(items: results, showParent: true)
                            .padding()
                    }
                }
                // Replacing the task cancels the previous search, including
                // the debounce when the user keeps typing.
                .id(term)
                .scrollDismissesKeyboard(.immediately)
            }
        }
        .background(Color.canvas)
        .navigationTitle("Search")
        .searchable(text: $text, placement: .navigationBarDrawer(displayMode: .always), prompt: "Search all libraries")
        .textInputAutocapitalization(.never)
        .autocorrectionDisabled()
    }
}
