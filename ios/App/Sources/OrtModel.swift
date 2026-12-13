import Foundation

/// Minimal wrapper over the ONNX Runtime C API (the C headers come in through Silbato-Bridging-Header.h).
/// One model, one input, one output, CPU only. Used from a single queue at a time.
final class OrtModel {

    enum Input {
        case float([Float])
        case uint8([UInt8])
    }

    struct OrtError: Error, LocalizedError {
        let message: String
        var errorDescription: String? { message }
    }

    private static let api: OrtApi = {
        guard let base = OrtGetApiBase(), let p = base.pointee.GetApi(UInt32(ORT_API_VERSION)) else {
            fatalError("ONNX Runtime API \(ORT_API_VERSION) is not available")
        }
        return p.pointee
    }()

    private static var env: OpaquePointer? = {
        var e: OpaquePointer?
        let st = api.CreateEnv!(ORT_LOGGING_LEVEL_WARNING, "silbato", &e)
        if st != nil { api.ReleaseStatus!(st) }
        return e
    }()

    private var session: OpaquePointer?
    private var memory: OpaquePointer?
    private var api: OrtApi { OrtModel.api }

    private func check(_ st: OpaquePointer?) throws {
        guard let st = st else { return }
        let msg = api.GetErrorMessage!(st).map { String(cString: $0) } ?? "ONNX Runtime error"
        api.ReleaseStatus!(st)
        throw OrtError(message: msg)
    }

    init(path: String, threads: Int) throws {
        guard OrtModel.env != nil else { throw OrtError(message: "ONNX Runtime could not start") }
        var opts: OpaquePointer?
        try check(api.CreateSessionOptions!(&opts))
        defer { api.ReleaseSessionOptions!(opts) }
        try check(api.SetIntraOpNumThreads!(opts, Int32(threads)))
        try check(api.SetSessionGraphOptimizationLevel!(opts, ORT_ENABLE_ALL))
        try check(api.CreateSession!(OrtModel.env, path, opts, &session))
        try check(api.CreateCpuMemoryInfo!(OrtArenaAllocator, OrtMemTypeDefault, &memory))
    }

    deinit {
        if let m = memory { api.ReleaseMemoryInfo!(m) }
        if let s = session { api.ReleaseSession!(s) }
    }

    /// Runs the model once. Returns the output tensor as floats.
    func run(inputName: String, input: Input, shape: [Int64], outputName: String) throws -> [Float] {
        switch input {
        case .float(var v):
            let bytes = v.count * MemoryLayout<Float>.size
            return try v.withUnsafeMutableBytes { try runRaw(inputName, $0.baseAddress, bytes, shape, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, outputName) }
        case .uint8(var v):
            let bytes = v.count
            return try v.withUnsafeMutableBytes { try runRaw(inputName, $0.baseAddress, bytes, shape, ONNX_TENSOR_ELEMENT_DATA_TYPE_UINT8, outputName) }
        }
    }

    private func runRaw(_ inputName: String, _ data: UnsafeMutableRawPointer?, _ bytes: Int, _ shape: [Int64],
                        _ type: ONNXTensorElementDataType, _ outputName: String) throws -> [Float] {
        var inValue: OpaquePointer?
        try check(api.CreateTensorWithDataAsOrtValue!(memory, data, bytes, shape, shape.count, type, &inValue))
        defer { api.ReleaseValue!(inValue) }

        var result: [Float] = []
        try inputName.withCString { inC in
            try outputName.withCString { outC in
                var inNames: [UnsafePointer<CChar>?] = [inC]
                var outNames: [UnsafePointer<CChar>?] = [outC]
                var inValues: [OpaquePointer?] = [inValue]
                var outValues: [OpaquePointer?] = [nil]
                try check(api.Run!(session, nil, &inNames, &inValues, 1, &outNames, 1, &outValues))
                defer { api.ReleaseValue!(outValues[0]) }

                var info: OpaquePointer?
                try check(api.GetTensorTypeAndShape!(outValues[0], &info))
                defer { api.ReleaseTensorTypeAndShapeInfo!(info) }
                var count = 0
                try check(api.GetTensorShapeElementCount!(info, &count))
                var ptr: UnsafeMutableRawPointer?
                try check(api.GetTensorMutableData!(outValues[0], &ptr))
                if let p = ptr, count > 0 {
                    result = Array(UnsafeBufferPointer(start: p.assumingMemoryBound(to: Float.self), count: count))
                }
            }
        }
        return result
    }
}
