#include "bridge.h"

#include <libtorrent/alert_types.hpp>
#include <libtorrent/announce_entry.hpp>
#include <libtorrent/magnet_uri.hpp>
#include <libtorrent/session.hpp>
#include <libtorrent/torrent_info.hpp>
#include <libtorrent/torrent_status.hpp>

#include <algorithm>
#include <map>
#include <stdexcept>
#include <string>
#include <vector>

namespace lt = libtorrent;

namespace {
struct Job {
    lt::torrent_handle handle;
    std::shared_ptr<const lt::torrent_info> info;
    std::vector<bool> notified;
};

lt::settings_pack defaults() {
    lt::settings_pack p;
    p.set_int(lt::settings_pack::connections_limit, 80);
    p.set_int(lt::settings_pack::alert_mask, 0);
    p.set_bool(lt::settings_pack::enable_upnp, false);
    p.set_bool(lt::settings_pack::enable_natpmp, false);
    p.set_bool(lt::settings_pack::enable_lsd, false);
    p.set_bool(lt::settings_pack::enable_dht, true);
    p.set_bool(lt::settings_pack::ssrf_mitigation, true);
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

void ani_destroy(void* ptr) { delete static_cast<Engine*>(ptr); }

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
        // Do not fetch other episodes in a season pack before file selection.
        p.flags |= lt::torrent_flags::default_dont_download | lt::torrent_flags::duplicate_is_error;
        p.flags &= ~(lt::torrent_flags::paused | lt::torrent_flags::auto_managed);
        e.jobs.emplace(id, Job{e.session.add_torrent(std::move(p))});
    });
}

void ani_remove(void* ptr, long long id) {
    invoke(ptr, [&](Engine& e) {
        e.session.remove_torrent(e.jobs.at(id).handle);
        e.jobs.erase(id);
    });
}

void ani_resume(void* ptr, long long id) {
    invoke(ptr, [&](Engine& e) { e.jobs.at(id).handle.resume(); });
}

void ani_save(void* ptr, long long id) {
    invoke(ptr, [&](Engine& e) { e.jobs.at(id).handle.flush_cache(); });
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
