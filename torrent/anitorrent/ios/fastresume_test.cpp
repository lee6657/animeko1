// Host-only integration test. Build this translation unit against the same
// libtorrent as iOS, without separately compiling bridge.cpp.
#include "bridge.cpp"

#include <filesystem>
#include <fstream>
#include <iostream>
#include <thread>

namespace fs = std::filesystem;

namespace {
void require(bool condition, char const* message) {
    if (!condition) throw std::runtime_error(message);
}

struct TempDirectory {
    std::string path = (fs::temp_directory_path() / "ani-resume-XXXXXX").string();
    TempDirectory() { require(::mkdtemp(path.data()) != nullptr, "cannot make temp directory"); }
    ~TempDirectory() {
        std::error_code ec;
        fs::remove_all(path, ec);
    }
};

auto make_engine() {
    auto settings = defaults();
    settings.set_bool(lt::settings_pack::enable_dht, false);
    settings.set_str(lt::settings_pack::listen_interfaces, "127.0.0.1:0");
    return std::unique_ptr<Engine, decltype(&ani_destroy)>(
        new Engine{lt::session{settings}}, &ani_destroy);
}

constexpr int piece_size = 16 * 1024;
std::string const first(piece_size, 'A');
std::string const second(piece_size, 'B');

void make_torrent(std::string const& path) {
    lt::entry torrent;
    auto& info = torrent["info"];
    info["name"] = "episode.mp4";
    info["length"] = piece_size * 2;
    info["piece length"] = piece_size;
    info["pieces"] = lt::hasher(first.data(), piece_size).final().to_string() +
                     lt::hasher(second.data(), piece_size).final().to_string();
    std::ofstream out(path, std::ios::binary);
    lt::bencode(std::ostreambuf_iterator<char>(out), torrent);
    require(out.good(), "cannot create torrent");
}

void wait_for_check(Engine* engine, int expected) {
    auto const end = std::chrono::steady_clock::now() + std::chrono::seconds(10);
    while (std::chrono::steady_clock::now() < end) {
        auto const* status = ani_poll(engine, 1);
        require(status != nullptr, ani_error(engine));
        auto const current = engine->jobs.at(1).handle.status();
        if ((current.state == lt::torrent_status::downloading ||
             current.state == lt::torrent_status::finished ||
             current.state == lt::torrent_status::seeding) && current.num_pieces == expected) return;
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
    }
    throw std::runtime_error("unexpected number of verified pieces");
}

void run() {
    TempDirectory temp;
    auto const torrent = temp.path + "/episode.torrent";
    auto const video = temp.path + "/episode.mp4";
    auto const resume = temp.path + "/fastresume";
    make_torrent(torrent);
    std::ofstream(video, std::ios::binary) << first << std::string(piece_size, 'X');
    auto const magnet = lt::make_magnet_uri(lt::torrent_info(torrent));
    auto restore_magnet = [&](std::string const& uri) {
        auto params = lt::parse_magnet_uri(uri);
        params.save_path = temp.path;
        return restore(params, resume);
    };
    require(!restore_magnet(magnet), "missing snapshot accepted");
    {
        auto engine = make_engine();
        require(ani_add(engine.get(), 1, nullptr, torrent.c_str(), temp.path.c_str(), nullptr),
                "could not open partial torrent");
        ani_priority(engine.get(), 1, 0, 4);
        wait_for_check(engine.get(), 1);
        ani_save(engine.get(), 1);
        auto params = lt::parse_magnet_uri(magnet);
        params.save_path = temp.path;
        require(restore(params, resume), "partial snapshot did not restore");
        require(params.ti && params.have_pieces.size() == 2 &&
                params.have_pieces[lt::piece_index_t{0}] && !params.have_pieces[lt::piece_index_t{1}],
                "wrong partial piece bitmap");
        require(params.file_priorities.empty() && params.piece_priorities.empty(), "priorities leaked");
        require(!restore_magnet("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567"),
                "mismatched magnet accepted");
        fs::remove(resume);
        ani_remove(engine.get(), 1);
        require(restore_magnet(magnet), "remove did not save");
    }
    {
        // With DHT disabled and no trackers this only succeeds if the magnet
        // obtains its metadata and piece map from the local snapshot.
        auto engine = make_engine();
        require(ani_add(engine.get(), 1, magnet.c_str(), nullptr, temp.path.c_str(), resume.c_str()),
                "could not reopen magnet");
        wait_for_check(engine.get(), 1);
        require(engine->jobs.at(1).handle.file_priority(lt::file_index_t{0}) == lt::dont_download,
                "unselected file started downloading");
        fs::remove(resume);
    }
    require(restore_magnet(magnet), "engine destruction did not save");
    auto const valid = read_snapshot(resume);
    std::ofstream(resume, std::ios::binary) << "not bencoded";
    require(!restore_magnet(magnet), "malformed snapshot accepted");
    require(replace_snapshot(resume, valid), "could not restore test data");
    fs::remove(video);
    require(!restore_magnet(magnet), "deleted cache file accepted");
    std::ofstream(video, std::ios::binary) << first << second;
    require(!restore_magnet(magnet), "stale snapshot accepted for changed file");
    {
        auto engine = make_engine();
        require(ani_add(engine.get(), 1, nullptr, torrent.c_str(), temp.path.c_str(), resume.c_str()),
                "stale snapshot blocked normal check");
        ani_priority(engine.get(), 1, 0, 4);
        wait_for_check(engine.get(), 2);
    }
    auto complete = lt::parse_magnet_uri(magnet);
    complete.save_path = temp.path;
    require(restore(complete, resume) && complete.have_pieces.count() == 2, "seed snapshot lost pieces");
}
}

int main() {
    try {
        run();
        std::cout << "fastresume checks passed\n";
    } catch (std::exception const& error) {
        std::cerr << error.what() << '\n';
        return 1;
    }
}
