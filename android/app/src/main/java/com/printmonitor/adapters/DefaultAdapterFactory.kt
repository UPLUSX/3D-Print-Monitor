// 从 C# src/PrintMonitor.Adapters/AdapterFactory.cs 移植。
// 冻结签名（lead）：com.printmonitor.adapters.DefaultAdapterFactory(context: Context) : AdapterFactory。
package com.printmonitor.adapters

import android.content.Context
import com.printmonitor.model.AdapterFactory
import com.printmonitor.model.Brands
import com.printmonitor.model.Device
import com.printmonitor.model.PrinterAdapter
import java.util.Locale

/**
 * 按品牌创建适配器。
 *
 * @param context 冻结签名要求；当前适配器实现（Paho / OkHttp）都不需要 Context，
 *                保留该参数是为了后续如需 Android 网络/证书能力时可直接接入，不破坏调用方接线。
 */
class DefaultAdapterFactory(
    @Suppress("unused") context: Context,
) : AdapterFactory {

    override fun create(device: Device, secret: String?): PrinterAdapter = createAdapter(device, secret)

    companion object {
        /**
         * 纯 JVM 的品牌分发逻辑（不依赖 Context），方便单元测试直接覆盖；
         * 行为与 C# AdapterFactory.Create 一致：brand 去空白 + 小写后匹配，
         * 拓竹缺访问码抛 IllegalArgumentException（C# ArgumentException），
         * 未知品牌抛 UnsupportedOperationException（C# NotSupportedException）。
         */
        internal fun createAdapter(device: Device, secret: String?): PrinterAdapter {
            val brand = device.brand.trim().lowercase(Locale.ROOT)

            return when (brand) {
                Brands.BAMBU -> BambuMqttAdapter(device, secret)
                Brands.CREALITY -> CrealityWsAdapter(device)
                Brands.SNAPMAKER -> MoonrakerAdapter(device)
                else -> throw UnsupportedOperationException("不支持的品牌：" + device.brand)
            }
        }
    }
}
