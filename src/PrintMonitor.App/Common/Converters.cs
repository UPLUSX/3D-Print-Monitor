using System.Globalization;
using System.Windows;
using System.Windows.Data;

namespace PrintMonitor.App.Common;

/// <summary>true 转 Collapsed，false 转 Visible。</summary>
public sealed class InverseBooleanToVisibilityConverter : IValueConverter
{
    public object Convert(object value, Type targetType, object parameter, CultureInfo culture)
        => value is bool b && b ? Visibility.Collapsed : Visibility.Visible;

    public object ConvertBack(object value, Type targetType, object parameter, CultureInfo culture)
        => value is Visibility v && v != Visibility.Visible;
}

/// <summary>int 与参数相等时为 true：用于分段控件（ConverterParameter 写段号）。</summary>
public sealed class IntEqualsToBooleanConverter : IValueConverter
{
    public object Convert(object value, Type targetType, object parameter, CultureInfo culture)
        => value is int n && int.TryParse(parameter as string, out var target) && n == target;

    public object ConvertBack(object value, Type targetType, object parameter, CultureInfo culture)
        => value is bool b && b && int.TryParse(parameter as string, out var target)
            ? target
            : Binding.DoNothing;
}

/// <summary>非空字符串转 Visible，空转 Collapsed。</summary>
public sealed class StringNotEmptyToVisibilityConverter : IValueConverter
{
    public object Convert(object value, Type targetType, object parameter, CultureInfo culture)
        => string.IsNullOrWhiteSpace(value as string) ? Visibility.Collapsed : Visibility.Visible;

    public object ConvertBack(object value, Type targetType, object parameter, CultureInfo culture)
        => Binding.DoNothing;
}
