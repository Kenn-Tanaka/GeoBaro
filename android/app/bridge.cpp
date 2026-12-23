#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <limits>
#include "spatial_pressure.h"
#include "jma_stations.h"

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_jp_geobaro_app_Core_adjust(JNIEnv* env, jobject, jdouble sea, jdouble temp, jdouble height) {
    double values[2];
    if (!SpatialPressureCalculator::ApplyElevation(sea, temp, height, values[0], values[1]))
        return nullptr;
    auto out = env->NewDoubleArray(2);
    if (!out) return nullptr;
    env->SetDoubleArrayRegion(out, 0, 2, values);
    return out;
}

namespace {
std::string serializeStation(std::size_t id, const JmaStation& s) {
    return std::to_string(id)+"|"+s.amedas_id+"|"+s.block_no+"|"+s.prec_no+"|"+s.name+"|"+
        std::to_string(s.lat)+"|"+std::to_string(s.lon)+"|"+std::to_string(s.alt)+"|"+std::to_string(s.barometer_m);
}
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_jp_geobaro_app_Core_nearbyAt(JNIEnv* env, jobject, jdouble lat, jdouble lon, jint date, jint hhmm,
                                 jboolean today, jint excluded, jboolean reference) {
    std::vector<std::pair<double, std::string>> rows;
    for (std::size_t id = 0; id < G_JMA_STATIONS.size(); ++id) {
        if (static_cast<int>(id) == excluded) continue;
        const auto& entry = G_JMA_STATIONS[id];
        JmaStation s;
        if ((today && !entry.amedas_pressure) || !entry.AtTime(date, hhmm, s) ||
            !std::isfinite(reference ? s.barometer_m : s.alt)) continue;
        double x, y, km;
        SpatialPressureCalculator::CalculateLocalCoordsKm(lat, lon, s.lat, s.lon, x, y, km);
        if (km <= SpatialPressureCalculator::kDefaultMaxRadiusKm)
            rows.emplace_back(km, serializeStation(id,s));
    }
    std::sort(rows.begin(), rows.end());
    int n = std::min<int>(rows.size(), SpatialPressureCalculator::kDefaultMaxStations);
    jclass strClass = env->FindClass("java/lang/String");
    if (!strClass) return nullptr;
    auto out = env->NewObjectArray(n, strClass, nullptr);
    env->DeleteLocalRef(strClass);
    if (!out) return nullptr;
    for (int i=0; i<n; ++i) {
        jstring s = env->NewStringUTF(rows[i].second.c_str());
        if (!s) return nullptr;
        env->SetObjectArrayElement(out, i, s);
        env->DeleteLocalRef(s);
    }
    return out;
}

extern "C" JNIEXPORT jstring JNICALL
Java_jp_geobaro_app_Core_stationAt(JNIEnv* env, jobject, jint id, jint date, jint hhmm) {
    JmaStation station;
    if (id < 0 || static_cast<std::size_t>(id) >= G_JMA_STATIONS.size() ||
        !G_JMA_STATIONS[id].AtTime(date,hhmm,station)) return nullptr;
    return env->NewStringUTF(serializeStation(id,station).c_str());
}

extern "C" JNIEXPORT jdouble JNICALL
Java_jp_geobaro_app_Core_elevation(JNIEnv*, jobject, jdouble sea, jdouble temp, jdouble pressure) {
    double meters;
    return SpatialPressureCalculator::EstimateElevation(sea, temp, pressure, meters)
        ? meters : std::numeric_limits<double>::quiet_NaN();
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_jp_geobaro_app_Core_estimate(JNIEnv* env, jobject, jdouble lat, jdouble lon, jdouble height, jdoubleArray data) {
    if (!data) return nullptr;
    const jsize len = env->GetArrayLength(data);
    if (len <= 0 || (len % 5) != 0) return nullptr;
    std::vector<SpatialStationInput> stations;
    stations.reserve(static_cast<std::size_t>(len / 5));
    for (jsize i = 0; i + 5 <= len; i += 5) {
        double v[5];
        env->GetDoubleArrayRegion(data, i, 5, v);
        stations.push_back({std::to_string(i), "", v[0], v[1], v[2], v[3], v[4]});
    }
    auto r = SpatialPressureCalculator::Evaluate(lat, lon, height, stations);
    if (!r.valid) return nullptr;
    // Eight result fields followed by (input index, distance, sea pressure) per station.
    const double method = r.method_used == SpatialInterpMethod::PlaneFit ? 0 :
                          r.method_used == SpatialInterpMethod::IDW ? 1 : 2;
    std::vector<double> values = {r.local_pressure, r.interpolated_sea_level_pressure,
        r.estimated_temp, double(r.stations_used.size()), r.interpolated_sea_level_temp,
        method, r.pressure_gradient_x, r.pressure_gradient_y};
    for (const auto& station : r.stations_used) {
        char* end = nullptr;
        long raw_idx = std::strtol(station.amedas_id.c_str(), &end, 10);
        if (end == station.amedas_id.c_str() || *end != '\0' || raw_idx < 0 || raw_idx >= len || (raw_idx % 5) != 0)
            return nullptr;
        values.push_back(static_cast<double>(raw_idx / 5));
        values.push_back(station.distance_km);
        values.push_back(station.sea_level_pressure);
    }
    auto out = env->NewDoubleArray(static_cast<jsize>(values.size()));
    if (!out) return nullptr;
    env->SetDoubleArrayRegion(out, 0, static_cast<jsize>(values.size()), values.data());
    return out;
}
