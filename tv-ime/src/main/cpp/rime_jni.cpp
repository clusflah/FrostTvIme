#include <jni.h>
#include <mutex>
#include <string>
#include "rime_api.h"

static RimeApi* rime = nullptr;
static RimeSessionId g_session = 0;
static std::mutex g_rime_mutex;
static std::string g_current_schema = "rime_frost_14key";

static std::string escape_json(const char* src) {
    if (!src) return "";
    std::string out;
    for (const unsigned char* p = reinterpret_cast<const unsigned char*>(src); *p != '\0'; ++p) {
        unsigned char c = *p;
        if (c == '\"') out += "\\\"";
        else if (c == '\\') out += "\\\\";
        else if (c == '\n') out += "\\n";
        else if (c == '\r') out += "\\r";
        else if (c == '\t') out += "\\t";
        else if (c < 0x20) continue;
        else out += static_cast<char>(c);
    }
    return out;
}

static void ensure_session_locked() {
    if (!rime) return;
    if (g_session == 0 || !rime->find_session(g_session)) {
        g_session = rime->create_session();
        if (g_session != 0) {
            rime->select_schema(g_session, g_current_schema.c_str());
        }
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_frost_tvime_RimeBridge_nativeInit(JNIEnv* env, jobject, jstring dataDir) {
    std::lock_guard<std::mutex> lock(g_rime_mutex);
    if (rime) return;
    const char* dir = env->GetStringUTFChars(dataDir, nullptr);
    rime = rime_get_api();

    RIME_STRUCT(RimeTraits, traits);
    traits.shared_data_dir = dir;
    traits.user_data_dir = dir;
    traits.app_name = "rime.frost.tv";

    rime->setup(&traits);
    rime->initialize(&traits);
    // 直接加载 PC/CI 预编译好的 build/*.bin，绝不在低配电视上触发重度部署
    ensure_session_locked();
    env->ReleaseStringUTFChars(dataDir, dir);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_frost_tvime_RimeBridge_nativeSelectSchema(JNIEnv* env, jobject, jstring schemaId) {
    std::lock_guard<std::mutex> lock(g_rime_mutex);
    ensure_session_locked();
    if (!rime || !g_session) return JNI_FALSE;
    const char* id = env->GetStringUTFChars(schemaId, nullptr);
    g_current_schema = id;
    Bool ok = rime->select_schema(g_session, id);
    env->ReleaseStringUTFChars(schemaId, id);
    return static_cast<jboolean>(ok);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_frost_tvime_RimeBridge_nativeProcessKey(JNIEnv*, jobject, jint keycode, jint mask) {
    std::lock_guard<std::mutex> lock(g_rime_mutex);
    ensure_session_locked();
    return (rime && g_session) ? static_cast<jboolean>(rime->process_key(g_session, keycode, mask)) : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_frost_tvime_RimeBridge_nativeSelectCandidate(JNIEnv*, jobject, jint index) {
    std::lock_guard<std::mutex> lock(g_rime_mutex);
    ensure_session_locked();
    return (rime && g_session)
        ? static_cast<jboolean>(rime->select_candidate_on_current_page(g_session, index))
        : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_frost_tvime_RimeBridge_nativeClear(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_rime_mutex);
    if (rime && g_session) {
        rime->clear_composition(g_session);
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_frost_tvime_RimeBridge_nativePollState(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> lock(g_rime_mutex);
    ensure_session_locked();
    std::string commitStr;
    std::string preeditStr;
    std::string candsJson = "[";

    if (rime && g_session) {
        RIME_STRUCT(RimeCommit, commit);
        if (rime->get_commit(g_session, &commit)) {
            if (commit.text) commitStr = escape_json(commit.text);
            rime->free_commit(&commit);
        }

        RIME_STRUCT(RimeContext, ctx);
        if (rime->get_context(g_session, &ctx)) {
            if (ctx.composition.preedit) preeditStr = escape_json(ctx.composition.preedit);
            for (int i = 0; i < ctx.menu.num_candidates; ++i) {
                if (i > 0) candsJson += ",";
                candsJson += "\"";
                candsJson += escape_json(ctx.menu.candidates[i].text);
                candsJson += "\"";
            }
            rime->free_context(&ctx);
        }
    }
    candsJson += "]";

    std::string result = "{\"commit\":\"" + commitStr +
                         "\",\"preedit\":\"" + preeditStr +
                         "\",\"candidates\":" + candsJson + "}";
    return env->NewStringUTF(result.c_str());
}
