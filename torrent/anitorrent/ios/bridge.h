#pragma once

#ifdef __cplusplus
extern "C" {
#endif

// Calls are serialized by the Kotlin owner. Returned views live until the
// next operation on this session and must be copied before releasing its lock.
typedef struct ani_stats {
    int state;
    int has_metadata;
    int download_rate;
    int upload_rate;
    float progress;
    long long total;
    long long total_done;
    long long all_download;
    long long all_upload;
    long long payload_download;
    long long payload_upload;
    int count;
    const int* completed;
} ani_stats;

typedef struct ani_info {
    const char* name;
    int files;
    int pieces;
    int piece_length;
    int last_size;
} ani_info;

typedef struct ani_file {
    const char* path;
    long long size;
} ani_file;

void* ani_create(void);
void ani_destroy(void* session);
int ani_config(void* session, const char* agent, const char* fingerprint, int down, int up, int ratio);
const char* ani_error(void* session);
int ani_add(void* session, long long id, const char* magnet, const char* file, const char* path, const char* resume);
void ani_remove(void* session, long long id);
void ani_resume(void* session, long long id);
void ani_save(void* session, long long id);
void ani_tracker(void* session, long long id, const char* url, int tier, int limit);
void ani_priority(void* session, long long id, int index, int priority);
void ani_deadline(void* session, long long id, int index, int milliseconds);
const char* ani_magnet(void* session, long long id);
const ani_stats* ani_poll(void* session, long long id);
const ani_info* ani_metadata(void* session, long long id);
const ani_file* ani_file_at(void* session, long long id, int index);

#ifdef __cplusplus
}
#endif
