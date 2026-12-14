#include "bridge.h"

#include <libtorrent/announce_entry.hpp>
#include <libtorrent/bdecode.hpp>
#include <libtorrent/bencode.hpp>
#include <libtorrent/hasher.hpp>
#include <libtorrent/magnet_uri.hpp>
#include <libtorrent/read_resume_data.hpp>
#include <libtorrent/session.hpp>
#include <libtorrent/torrent_info.hpp>
#include <libtorrent/torrent_status.hpp>
#include <libtorrent/write_resume_data.hpp>

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cstdio>
#include <fcntl.h>
#include <map>
#include <stdexcept>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

namespace lt = libtorrent;

namespace {
struct Job {
    lt::torrent_handle handle;
    std::string directory;
    std::string resume;
    std::shared_ptr<const lt::torrent_info> info;
    std::vector<bool> notified;
    std::chrono::steady_clock::time_point last_save = std::chrono::steady_clock::now();
};

constexpr std::size_t max_resume_size = 32 * 1024 * 1024;
constexpr char checksum_key[] = "animeko-checksum";

// Preserve the standard libtorrent format. Our extra field also protects the
// piece map against corruption and against replaced or truncated cache files.
std::string checksum(lt::entry const& snapshot, lt::torrent_info const& info, std::string const& dir) {
    std::vector<char> bytes;
    lt::bencode(std::back_inserter(bytes), snapshot);
    lt::hasher256 hash;
    hash.update(bytes.data(), int(bytes.size()));
    auto const& files = info.files();
    for (int i = 0; i < files.num_files(); ++i) {
        lt::file_index_t index{i};
        if (files.pad_file_at(index)) continue;
        auto const file = files.file_path(index, dir);
        struct stat st{};
        if (::lstat(file.c_str(), &st) < 0) {
            // Unselected files in a pack need not exist.
            if (errno != ENOENT) throw std::runtime_error("Cannot inspect cached file");
            hash.update("-", 1);
            continue;
        }
        if (!S_ISREG(st.st_mode) || file == dir + "/fastresume")
            throw std::runtime_error("Unexpected cache file");
#ifdef __APPLE__
        auto const time = st.st_mtimespec;
#else
        auto const time = st.st_mtim;
#endif
        auto stamp = std::to_string(st.st_ino) + ":" + std::to_string(st.st_size) + ":" +
                     std::to_string(time.tv_sec) + ":" + std::to_string(time.tv_nsec) + ";";
        hash.update(stamp.data(), int(stamp.size()));
    }
    return hash.final().to_string();
}

std::vector<char> read_snapshot(std::string const& path) {
    int fd = ::open(path.c_str(), O_RDONLY | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) return {};
    struct stat st{};
    std::vector<char> bytes;
    try {
        if (::fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_size > 0 && st.st_size <= max_resume_size) {
            bytes.resize(st.st_size);
            for (std::size_t offset = 0; offset < bytes.size();) {
                auto n = ::read(fd, bytes.data() + offset, bytes.size() - offset);
                if (n < 0 && errno == EINTR) continue;
                if (n <= 0) { bytes.clear(); break; }
                offset += n;
            }
        }
    } catch (...) {
        ::close(fd);
        throw;
    }
    ::close(fd);
    return bytes;
}

bool restore(lt::add_torrent_params& p, std::string const& path) noexcept {
    try {
        auto bytes = read_snapshot(path);
        if (bytes.empty()) return false;
        lt::error_code ec;
        auto const node = lt::bdecode(lt::span<char const>(bytes), ec);
        if (ec || node.type() != lt::bdecode_node::dict_t ||
            node.data_section().size() != int(bytes.size())) return false;
        auto const digest = node.dict_find_string_value(checksum_key);
        if (digest.size() != 32) return false;
        auto saved = lt::read_resume_data(node, ec);
        if (ec || !saved.ti || !saved.ti->is_valid()) return false;
        auto const wanted = p.ti ? p.ti->info_hashes() : p.info_hashes;
        auto const actual = saved.ti->info_hashes();
        if ((!wanted.has_v1() && !wanted.has_v2()) ||
            (wanted.has_v1() && wanted.v1 != actual.v1) ||
            (wanted.has_v2() && wanted.v2 != actual.v2) ||
            saved.info_hashes != actual ||
            saved.have_pieces.size() != saved.ti->num_pieces()) return false;
        lt::entry snapshot(node);
        snapshot.dict().erase(checksum_key);
        if (std::string(digest.data(), digest.size()) != checksum(snapshot, *saved.ti, p.save_path)) return false;

        // Only restore verified storage state, never saved URLs, priorities,
        // paths, renamed files, peer endpoints, flags or network settings.
        if (!p.ti) p.ti = std::move(saved.ti);
        p.have_pieces = std::move(saved.have_pieces);
        p.unfinished_pieces = std::move(saved.unfinished_pieces);
        p.merkle_trees = std::move(saved.merkle_trees);
        p.merkle_tree_mask = std::move(saved.merkle_tree_mask);
        p.verified_leaf_hashes = std::move(saved.verified_leaf_hashes);
        p.total_uploaded = saved.total_uploaded;
        p.total_downloaded = saved.total_downloaded;
        return true;
    } catch (...) {
        // A bad snapshot must never make the original magnet/torrent unplayable.
        return false;
    }
}

bool replace_snapshot(std::string const& path, std::vector<char> const& bytes) {
    if (bytes.empty() || bytes.size() > max_resume_size) return false;
    std::string temp = path + ".XXXXXX";
    int fd = ::mkstemp(temp.data());
    if (fd < 0) return false;
    std::size_t offset = 0;
    while (offset < bytes.size()) {
        auto n = ::write(fd, bytes.data() + offset, bytes.size() - offset);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        offset += n;
    }
    bool complete = offset == bytes.size() && ::fsync(fd) == 0;
    if (::close(fd) == 0 && complete && ::rename(temp.c_str(), path.c_str()) == 0) return true;
    ::unlink(temp.c_str());
    return false;
}

bool save(Job& job) noexcept {
    try {
        auto const status = job.handle.status(lt::status_flags_t{});
        if (!status.has_metadata || status.errc ||
            (status.state != lt::torrent_status::downloading && status.state != lt::torrent_status::finished &&
             status.state != lt::torrent_status::seeding)) return false;
        // Called only on an IO worker. The synchronous API never drains the
        // session's alert queue or consumes notifications for another torrent.
        job.handle.flush_cache();
        auto params = job.handle.get_resume_data(lt::torrent_handle::save_info_dict);
        if (!params.ti || params.have_pieces.size() != params.ti->num_pieces()) return false;
        auto snapshot = lt::write_resume_data(params);
        auto digest = checksum(snapshot, *params.ti, job.directory);
        snapshot[checksum_key] = digest;
        std::vector<char> bytes;
        lt::bencode(std::back_inserter(bytes), snapshot);
        return replace_snapshot(job.resume, bytes);
    } catch (...) {
        return false;
    }
}

lt::settings_pack defaults() {
    lt::settings_pack p;
    p.set_int(lt::settings_pack::connections_limit, 80);
    p.set_int(lt::settings_pack::alert_mask, 0);
    p.set_bool(lt::settings_pack::enable_upnp, false);
    p.set_bool(lt::settings_pack::enable_natpmp, false);
    p.set_bool(lt::settings_pack::enable_lsd, false);
    p.set_bool(lt::settings_pack::enable_dht, true);
    p.set_bool(lt::settings_pack::ssrf_mitigation, true);
    p.set_bool(lt::settings_pack::validate_https_trackers, true);
    return p;
}

struct Engine {
    lt::session session{defaults()};
    std::map<long long, Job> jobs;
    std::string error;
    std::string text;
    std::vector<int> completed;
    ani_stats stats{};
    ani_info info{};
    ani_file file{};
};

// Never propagate a C++ exception through a Kotlin/Native frame.
template<class F>
bool invoke(void* ptr, F f) noexcept {
    auto& engine = *static_cast<Engine*>(ptr);
    try {
        f(engine);
        return true;
    } catch (std::exception const& e) {
        engine.error = e.what();
    } catch (...) {
        engine.error = "libtorrent operation failed";
    }
    return false;
}
}

void* ani_create() {
    try { return new Engine; } catch (...) { return nullptr; }
}

void ani_destroy(void* ptr) {
    auto* engine = static_cast<Engine*>(ptr);
    if (!engine) return;
    for (auto& item : engine->jobs) save(item.second);
    delete engine;
}

const char* ani_error(void* ptr) { return static_cast<Engine*>(ptr)->error.c_str(); }

int ani_config(void* ptr, const char* agent, const char* fingerprint, int down, int up, int ratio) {
    return invoke(ptr, [&](Engine& e) {
        lt::settings_pack p;
        p.set_str(lt::settings_pack::user_agent, agent);
        p.set_str(lt::settings_pack::peer_fingerprint, fingerprint);
        p.set_int(lt::settings_pack::download_rate_limit, down);
        p.set_int(lt::settings_pack::upload_rate_limit, up);
        p.set_int(lt::settings_pack::share_ratio_limit, ratio);
        e.session.apply_settings(p);
    });
}

int ani_add(void* ptr, long long id, const char* magnet, const char* file, const char* path, const char* resume) {
    return invoke(ptr, [&](Engine& e) {
        lt::add_torrent_params p;
        if (magnet) p = lt::parse_magnet_uri(magnet);
        else if (file) p.ti = std::make_shared<lt::torrent_info>(std::string(file));
        else throw std::invalid_argument("Missing torrent or magnet");
        p.save_path = path;
        auto const checkpoint = std::string(path) + "/fastresume";
        if (resume && checkpoint == resume) restore(p, checkpoint);
        // Do not fetch other episodes in a season pack before file selection.
        p.file_priorities.clear();
        p.piece_priorities.clear();
        p.flags |= lt::torrent_flags::default_dont_download | lt::torrent_flags::duplicate_is_error;
        p.flags &= ~(lt::torrent_flags::paused | lt::torrent_flags::auto_managed);
        e.jobs.emplace(id, Job{e.session.add_torrent(std::move(p)), path, checkpoint});
    });
}

void ani_remove(void* ptr, long long id) {
    invoke(ptr, [&](Engine& e) {
        auto& job = e.jobs.at(id);
        save(job);
        e.session.remove_torrent(job.handle);
        e.jobs.erase(id);
    });
}

void ani_resume(void* ptr, long long id) {
    invoke(ptr, [&](Engine& e) { e.jobs.at(id).handle.resume(); });
}

void ani_save(void* ptr, long long id) {
    invoke(ptr, [&](Engine& e) { save(e.jobs.at(id)); });
}

void ani_tracker(void* ptr, long long id, const char* url, int tier, int limit) {
    invoke(ptr, [&](Engine& e) {
        lt::announce_entry tracker(url);
        tracker.tier = tier;
        tracker.fail_limit = limit;
        e.jobs.at(id).handle.add_tracker(tracker);
    });
}

void ani_priority(void* ptr, long long id, int index, int priority) {
    invoke(ptr, [&](Engine& e) {
        e.jobs.at(id).handle.file_priority(lt::file_index_t{index},
            lt::download_priority_t{static_cast<unsigned char>(priority)});
    });
}

void ani_deadline(void* ptr, long long id, int index, int milliseconds) {
    invoke(ptr, [&](Engine& e) {
        auto& handle = e.jobs.at(id).handle;
        if (index < 0) handle.clear_piece_deadlines();
        else handle.set_piece_deadline(lt::piece_index_t{index}, std::max(milliseconds, 0));
    });
}

const char* ani_magnet(void* ptr, long long id) {
    if (!invoke(ptr, [&](Engine& e) { e.text = lt::make_magnet_uri(e.jobs.at(id).handle); }))
        return nullptr;
    return static_cast<Engine*>(ptr)->text.c_str();
}

const ani_stats* ani_poll(void* ptr, long long id) {
    if (!invoke(ptr, [&](Engine& e) {
        auto& job = e.jobs.at(id);
        auto s = job.handle.status(lt::torrent_handle::query_pieces);
        if (s.errc) throw std::runtime_error(s.errc.message());
        auto const now = std::chrono::steady_clock::now();
        if (now - job.last_save >= std::chrono::seconds(30)) {
            job.last_save = now;
            if (s.need_save_resume) save(job);
        }
        if (s.has_metadata && !job.info) job.info = job.handle.torrent_file();
        // Diff bitfields rather than relying on piece_finished_alert: checked
        // files and already-present pieces may never produce those alerts.
        e.completed.clear();
        if (job.info && (s.state == lt::torrent_status::downloading ||
                         s.state == lt::torrent_status::finished ||
                         s.state == lt::torrent_status::seeding)) {
            job.notified.resize(job.info->num_pieces());
            for (int i = 0; i < job.info->num_pieces(); ++i) {
                if (job.notified[i]) continue;
                if (s.is_seeding || (i < s.pieces.size() && s.pieces[lt::piece_index_t{i}])) {
                    e.completed.push_back(i);
                    job.notified[i] = true;
                }
            }
        }
        e.stats = {int(s.state), job.info != nullptr, s.download_payload_rate, s.upload_payload_rate,
            s.progress, s.total_wanted, s.total_wanted_done, s.all_time_download, s.all_time_upload,
            s.total_payload_download, s.total_payload_upload, int(e.completed.size()), e.completed.data()};
    })) return nullptr;
    return &static_cast<Engine*>(ptr)->stats;
}

const ani_info* ani_metadata(void* ptr, long long id) {
    if (!invoke(ptr, [&](Engine& e) {
        auto const& info = e.jobs.at(id).info;
        if (!info || info->num_pieces() < 1) throw std::runtime_error("Metadata unavailable");
        e.info = {info->name().c_str(), info->num_files(), info->num_pieces(), info->piece_length(),
                  info->piece_size(lt::piece_index_t{info->num_pieces() - 1})};
    })) return nullptr;
    return &static_cast<Engine*>(ptr)->info;
}

const ani_file* ani_file_at(void* ptr, long long id, int index) {
    if (!invoke(ptr, [&](Engine& e) {
        auto const& info = e.jobs.at(id).info;
        if (!info || index < 0 || index >= info->num_files()) throw std::out_of_range("Invalid file index");
        lt::file_index_t i{index};
        auto const& files = info->files();
        e.text = files.file_path(i);
        e.file = {e.text.c_str(), files.file_size(i)};
    })) return nullptr;
    return &static_cast<Engine*>(ptr)->file;
}
