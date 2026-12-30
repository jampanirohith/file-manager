using System.Windows;
using System.Windows.Markup;
using System.Windows.Media;
using Microsoft.Win32;
using PersonalServer.App.Services;

namespace PersonalServer.App.Views;

/// <summary>
/// The look: Google Drive's. A pale blue-grey frame with a white rounded work area, pill-shaped buttons and a pill-shaped highlight for the page you are on, in a light
/// and a dark variant. Colours live in application resources, so changing the theme restyles every open window at once.
/// Control templates are parsed from XAML text at start; if one fails to parse the control keeps Windows' default look and the failure is logged.
/// </summary>
public static class Theme
{
    public static bool IsDark { get; private set; }
    public static string Mode { get; private set; } = "light";
    public static event Action? Changed;

    public static readonly FontFamily TextFont = new("Segoe UI Variable Text, Segoe UI");
    public static readonly FontFamily DisplayFont = new("Segoe UI Variable Display, Segoe UI Variable Text, Segoe UI");

    private static readonly Dictionary<string, (string Light, string Dark)> Tokens = new()
    {
        ["BgBrush"] = ("#F8FAFD", "#131314"),              // the frame: top bar and left rail
        ["SurfaceBrush"] = ("#FFFFFF", "#1E1F20"),         // the work area
        ["RaisedBrush"] = ("#F0F4F9", "#282A2C"),          // cards and fields on the work area
        ["HighBrush"] = ("#E9EEF6", "#333537"),            // hovered and filled areas
        ["MenuBrush"] = ("#FFFFFF", "#2B2D30"),
        ["FabBrush"] = ("#FFFFFF", "#37393B"),
        ["PillBrush"] = ("#C2E7FF", "#004A77"),            // the page you are on, tonal buttons
        ["OnPillBrush"] = ("#001D35", "#C2E7FF"),
        ["TextBrush"] = ("#1F1F1F", "#E3E3E3"),
        ["Text2Brush"] = ("#444746", "#C4C7C5"),
        ["Text3Brush"] = ("#5F6368", "#9AA0A6"),
        ["OutlineBrush"] = ("#747775", "#8E918F"),
        ["HairlineBrush"] = ("#E1E3E1", "#444746"),
        ["AccentBrush"] = ("#0B57D0", "#A8C7FA"),
        ["OnAccentBrush"] = ("#FFFFFF", "#062E6F"),
        ["LinkBrush"] = ("#0B57D0", "#A8C7FA"),
        ["OkBrush"] = ("#146C2E", "#6DD58C"),
        ["ErrorBrush"] = ("#B3261E", "#F2B8B5"),
        ["WarnBrush"] = ("#B06000", "#FDD663"),
        ["HoverBrush"] = ("#0F1F1F1F", "#14E3E3E3"),
        ["OfflineBrush"] = ("#34A853", "#34A853"),          // the green of "available on this PC" (the same green Drive uses)
        ["OnOfflineBrush"] = ("#FFFFFF", "#FFFFFF"),
        // device kinds: a tinted circle with a coloured icon, like Drive's file types
        ["KindPhoneBg"] = ("#E8F0FE", "#1C3359"), ["KindPhoneFg"] = ("#1A73E8", "#8AB4F8"),
        ["KindTabletBg"] = ("#E6F4EA", "#173A24"), ["KindTabletFg"] = ("#188038", "#81C995"),
        ["KindLaptopBg"] = ("#FEF3D6", "#43361A"), ["KindLaptopFg"] = ("#B06000", "#FDD663"),
        ["KindDesktopBg"] = ("#F3E8FD", "#33214A"), ["KindDesktopFg"] = ("#9334E6", "#D7AEFB"),
    };

    public static Color Parse(string hex) => (Color)ColorConverter.ConvertFromString(hex);

    private static SolidColorBrush Make(string hex) { var b = new SolidColorBrush(Parse(hex)); b.Freeze(); return b; }

    /// <summary>Applies "light", "dark" or "system" (follow Windows). Safe to call repeatedly.</summary>
    public static void Apply(string? mode)
    {
        Mode = mode is "dark" or "light" ? mode : mode == "system" ? "system" : "light";
        IsDark = Mode == "dark" || (Mode == "system" && SystemPrefersDark());
        var res = Application.Current.Resources;
        foreach (var (key, pair) in Tokens) res[key] = Make(IsDark ? pair.Dark : pair.Light);
        Changed?.Invoke();
    }

    /// <summary>The colour the theme gives a name (used for the title bar, which is drawn by Windows).</summary>
    public static Color? ColorOf(string key) => (Application.Current?.TryFindResource(key) as SolidColorBrush)?.Color;

    public static Brush Brush(string key) => Application.Current.TryFindResource(key) as Brush ?? System.Windows.Media.Brushes.Magenta;

    public static bool SystemPrefersDark()
    {
        try { using var k = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize"); return k?.GetValue("AppsUseLightTheme") is int v && v == 0; }
        catch (Exception) { return false; }
    }

    private static bool _styled;

    /// <summary>Loads the control styles once.</summary>
    public static void LoadStyles()
    {
        if (_styled) return; _styled = true;
        foreach (var (name, xaml) in new[] { ("controls", ControlsXaml), ("scrollbars", ScrollXaml) })
        {
            try { Application.Current.Resources.MergedDictionaries.Add((ResourceDictionary)XamlReader.Parse(xaml)); }
            catch (Exception e) { Log.Error($"Couldn't load the {name} styles; those controls keep Windows' look", e); }
        }
    }

    private const string ControlsXaml = """
<ResourceDictionary xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation" xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml">

  <!-- keyboard focus outlines (shown for the keyboard only, never after a mouse click) -->
  <Style x:Key="PsFocusPill">
    <Setter Property="Control.Template">
      <Setter.Value><ControlTemplate><Border CornerRadius="22" BorderBrush="{DynamicResource AccentBrush}" BorderThickness="2" Margin="-3" IsHitTestVisible="False"/></ControlTemplate></Setter.Value>
    </Setter>
  </Style>
  <!-- the ring for the big button and the left rail traces the shape itself, so it can't be cut off at the edge of the panel it sits in -->
  <Style x:Key="PsFocusFab">
    <Setter Property="Control.Template">
      <Setter.Value><ControlTemplate><Border CornerRadius="18" BorderBrush="{DynamicResource AccentBrush}" BorderThickness="2" Margin="2,2,2,4" IsHitTestVisible="False"/></ControlTemplate></Setter.Value>
    </Setter>
  </Style>
  <Style x:Key="PsFocusNav">
    <Setter Property="Control.Template">
      <Setter.Value><ControlTemplate><Border CornerRadius="21" BorderBrush="{DynamicResource AccentBrush}" BorderThickness="2" Margin="0" IsHitTestVisible="False"/></ControlTemplate></Setter.Value>
    </Setter>
  </Style>
  <Style x:Key="PsFocusRound">
    <Setter Property="Control.Template">
      <Setter.Value><ControlTemplate><Border CornerRadius="22" BorderBrush="{DynamicResource AccentBrush}" BorderThickness="2" Margin="-2" IsHitTestVisible="False"/></ControlTemplate></Setter.Value>
    </Setter>
  </Style>
  <Style x:Key="PsFocusBox">
    <Setter Property="Control.Template">
      <Setter.Value><ControlTemplate><Border CornerRadius="10" BorderBrush="{DynamicResource AccentBrush}" BorderThickness="2" Margin="-2" IsHitTestVisible="False"/></ControlTemplate></Setter.Value>
    </Setter>
  </Style>

  <!-- buttons: outlined (normal), filled (primary), tonal, text (quiet) and red text (danger) -->
  <Style x:Key="PsButton" TargetType="Button">
    <Setter Property="Foreground" Value="{DynamicResource AccentBrush}"/>
    <Setter Property="Background" Value="Transparent"/>
    <Setter Property="BorderBrush" Value="{DynamicResource OutlineBrush}"/>
    <Setter Property="Padding" Value="20,0"/>
    <Setter Property="MinHeight" Value="38"/>
    <Setter Property="FontSize" Value="14"/>
    <Setter Property="FontWeight" Value="Medium"/>
    <Setter Property="Cursor" Value="Hand"/>
    <Setter Property="VerticalAlignment" Value="Center"/>
    <Setter Property="FocusVisualStyle" Value="{StaticResource PsFocusPill}"/>
    <Setter Property="Template">
      <Setter.Value>
        <ControlTemplate TargetType="Button">
          <Grid>
            <Border x:Name="B" CornerRadius="19" Background="{TemplateBinding Background}" BorderBrush="{TemplateBinding BorderBrush}" BorderThickness="1"/>
            <!-- a wash of the button's own text colour: lighter when the pointer is over it, stronger while it is pressed -->
            <Border x:Name="Over" CornerRadius="19" Background="{TemplateBinding Foreground}" Opacity="0"/>
            <ContentPresenter Margin="{TemplateBinding Padding}" HorizontalAlignment="Center" VerticalAlignment="Center"/>
          </Grid>
          <ControlTemplate.Triggers>
            <Trigger Property="IsMouseOver" Value="True"><Setter TargetName="Over" Property="Opacity" Value="0.09"/></Trigger>
            <Trigger Property="IsPressed" Value="True"><Setter TargetName="Over" Property="Opacity" Value="0.16"/></Trigger>
            <Trigger Property="IsEnabled" Value="False"><Setter Property="Opacity" Value="0.42"/><Setter TargetName="Over" Property="Opacity" Value="0"/><Setter Property="Cursor" Value="Arrow"/></Trigger>
          </ControlTemplate.Triggers>
        </ControlTemplate>
      </Setter.Value>
    </Setter>
  </Style>

  <Style x:Key="PsPrimary" TargetType="Button" BasedOn="{StaticResource PsButton}">
    <Setter Property="Foreground" Value="{DynamicResource OnAccentBrush}"/>
    <Setter Property="Background" Value="{DynamicResource AccentBrush}"/>
    <Setter Property="BorderBrush" Value="Transparent"/>
  </Style>

  <Style x:Key="PsTonal" TargetType="Button" BasedOn="{StaticResource PsButton}">
    <Setter Property="Foreground" Value="{DynamicResource OnPillBrush}"/>
    <Setter Property="Background" Value="{DynamicResource PillBrush}"/>
    <Setter Property="BorderBrush" Value="Transparent"/>
  </Style>

  <Style x:Key="PsQuiet" TargetType="Button" BasedOn="{StaticResource PsButton}">
    <Setter Property="Foreground" Value="{DynamicResource AccentBrush}"/>
    <Setter Property="Background" Value="Transparent"/>
    <Setter Property="BorderBrush" Value="Transparent"/>
    <Setter Property="Padding" Value="14,0"/>
  </Style>

  <Style x:Key="PsDanger" TargetType="Button" BasedOn="{StaticResource PsButton}">
    <Setter Property="Foreground" Value="{DynamicResource ErrorBrush}"/>
    <Setter Property="Background" Value="Transparent"/>
    <Setter Property="BorderBrush" Value="Transparent"/>
    <Setter Property="Padding" Value="14,0"/>
  </Style>

  <!-- a round button with only an icon -->
  <Style x:Key="PsIconButton" TargetType="Button">
    <Setter Property="Foreground" Value="{DynamicResource Text2Brush}"/>
    <Setter Property="Width" Value="40"/>
    <Setter Property="Height" Value="40"/>
    <Setter Property="Cursor" Value="Hand"/>
    <Setter Property="VerticalAlignment" Value="Center"/>
    <Setter Property="FocusVisualStyle" Value="{StaticResource PsFocusRound}"/>
    <Setter Property="Template">
      <Setter.Value>
        <ControlTemplate TargetType="Button">
          <Grid Background="Transparent">
            <Border x:Name="Over" CornerRadius="20" Background="{TemplateBinding Foreground}" Opacity="0"/>
            <ContentPresenter HorizontalAlignment="Center" VerticalAlignment="Center"/>
          </Grid>
          <ControlTemplate.Triggers>
            <Trigger Property="IsMouseOver" Value="True"><Setter TargetName="Over" Property="Opacity" Value="0.09"/></Trigger>
            <Trigger Property="IsPressed" Value="True"><Setter TargetName="Over" Property="Opacity" Value="0.16"/></Trigger>
            <Trigger Property="IsEnabled" Value="False"><Setter Property="Opacity" Value="0.4"/><Setter TargetName="Over" Property="Opacity" Value="0"/><Setter Property="Cursor" Value="Arrow"/></Trigger>
          </ControlTemplate.Triggers>
        </ControlTemplate>
      </Setter.Value>
    </Setter>
  </Style>

  <!-- the big "Add device" button at the top of the left rail -->
  <Style x:Key="PsFab" TargetType="Button">
    <Setter Property="Foreground" Value="{DynamicResource TextBrush}"/>
    <Setter Property="Height" Value="56"/>
    <Setter Property="FontSize" Value="14"/>
    <Setter Property="FontWeight" Value="Medium"/>
    <Setter Property="Cursor" Value="Hand"/>
    <Setter Property="FocusVisualStyle" Value="{StaticResource PsFocusFab}"/>
    <Setter Property="Template">
      <Setter.Value>
        <ControlTemplate TargetType="Button">
          <Grid Margin="2,2,2,4">
            <!-- no blurred shadow (it costs graphics work on every redraw): a thin edge keeps it apart from the page -->
            <Border x:Name="B" CornerRadius="16" Background="{DynamicResource FabBrush}" BorderBrush="{DynamicResource HairlineBrush}" BorderThickness="1"/>
            <Border x:Name="Over" CornerRadius="16" Background="{TemplateBinding Foreground}" Opacity="0"/>
            <ContentPresenter Margin="20,0,24,0" HorizontalAlignment="Left" VerticalAlignment="Center"/>
          </Grid>
          <ControlTemplate.Triggers>
            <Trigger Property="IsMouseOver" Value="True"><Setter TargetName="Over" Property="Opacity" Value="0.09"/></Trigger>
            <Trigger Property="IsPressed" Value="True"><Setter TargetName="Over" Property="Opacity" Value="0.16"/></Trigger>
            <Trigger Property="IsEnabled" Value="False"><Setter Property="Opacity" Value="0.42"/><Setter TargetName="Over" Property="Opacity" Value="0"/><Setter Property="Cursor" Value="Arrow"/></Trigger>
          </ControlTemplate.Triggers>
        </ControlTemplate>
      </Setter.Value>
    </Setter>
  </Style>

  <!-- an entry in a pop-up menu -->
  <Style x:Key="PsMenuItem" TargetType="Button">
    <Setter Property="Foreground" Value="{DynamicResource TextBrush}"/>
    <Setter Property="FontSize" Value="14"/>
    <Setter Property="Height" Value="40"/>
    <Setter Property="Cursor" Value="Hand"/>
    <Setter Property="HorizontalContentAlignment" Value="Stretch"/>
    <Setter Property="FocusVisualStyle" Value="{x:Null}"/>
    <Setter Property="Template">
      <Setter.Value>
        <ControlTemplate TargetType="Button">
          <Grid Background="Transparent">
            <Border x:Name="Over" Background="{TemplateBinding Foreground}" Opacity="0"/>
            <ContentPresenter Margin="16,0,16,0" HorizontalAlignment="Stretch" VerticalAlignment="Center"/>
          </Grid>
          <ControlTemplate.Triggers>
            <Trigger Property="IsMouseOver" Value="True"><Setter TargetName="Over" Property="Opacity" Value="0.09"/></Trigger>
            <Trigger Property="IsKeyboardFocused" Value="True"><Setter TargetName="Over" Property="Opacity" Value="0.12"/></Trigger>
            <Trigger Property="IsPressed" Value="True"><Setter TargetName="Over" Property="Opacity" Value="0.16"/></Trigger>
            <Trigger Property="IsEnabled" Value="False"><Setter Property="Opacity" Value="0.4"/><Setter TargetName="Over" Property="Opacity" Value="0"/><Setter Property="Cursor" Value="Arrow"/></Trigger>
          </ControlTemplate.Triggers>
        </ControlTemplate>
      </Setter.Value>
    </Setter>
  </Style>

  <!-- a row in a list: a little shading when the pointer is over it -->
  <Style x:Key="PsListRow" TargetType="Border">
    <Setter Property="Background" Value="Transparent"/>
    <Style.Triggers>
      <Trigger Property="IsMouseOver" Value="True"><Setter Property="Background" Value="{DynamicResource HoverBrush}"/></Trigger>
    </Style.Triggers>
  </Style>

  <Style x:Key="PsSwitch" TargetType="ToggleButton">
    <Setter Property="Cursor" Value="Hand"/>
    <Setter Property="FocusVisualStyle" Value="{StaticResource PsFocusRound}"/>
    <Setter Property="VerticalAlignment" Value="Center"/>
    <Setter Property="Template">
      <Setter.Value>
        <ControlTemplate TargetType="ToggleButton">
          <Grid Width="48" Height="28" Background="Transparent" SnapsToDevicePixels="True">
            <Border x:Name="Track" CornerRadius="14" Background="Transparent" BorderBrush="{DynamicResource OutlineBrush}" BorderThickness="2"/>
            <Ellipse x:Name="Knob" Width="12" Height="12" HorizontalAlignment="Left" Margin="8,0,0,0" Fill="{DynamicResource OutlineBrush}"/>
          </Grid>
          <ControlTemplate.Triggers>
            <Trigger Property="IsChecked" Value="True">
              <Setter TargetName="Track" Property="Background" Value="{DynamicResource AccentBrush}"/>
              <Setter TargetName="Track" Property="BorderBrush" Value="{DynamicResource AccentBrush}"/>
              <Setter TargetName="Knob" Property="Width" Value="20"/>
              <Setter TargetName="Knob" Property="Height" Value="20"/>
              <Setter TargetName="Knob" Property="HorizontalAlignment" Value="Right"/>
              <Setter TargetName="Knob" Property="Margin" Value="0,0,4,0"/>
              <Setter TargetName="Knob" Property="Fill" Value="{DynamicResource OnAccentBrush}"/>
            </Trigger>
            <MultiTrigger>
              <MultiTrigger.Conditions><Condition Property="IsMouseOver" Value="True"/><Condition Property="IsChecked" Value="False"/></MultiTrigger.Conditions>
              <Setter TargetName="Track" Property="BorderBrush" Value="{DynamicResource Text2Brush}"/>
              <Setter TargetName="Knob" Property="Fill" Value="{DynamicResource Text2Brush}"/>
            </MultiTrigger>
            <Trigger Property="IsEnabled" Value="False"><Setter Property="Opacity" Value="0.45"/><Setter Property="Cursor" Value="Arrow"/></Trigger>
          </ControlTemplate.Triggers>
        </ControlTemplate>
      </Setter.Value>
    </Setter>
  </Style>

  <Style x:Key="PsTextBox" TargetType="TextBox">
    <Setter Property="Foreground" Value="{DynamicResource TextBrush}"/>
    <Setter Property="Background" Value="Transparent"/>
    <Setter Property="BorderBrush" Value="{DynamicResource OutlineBrush}"/>
    <Setter Property="CaretBrush" Value="{DynamicResource TextBrush}"/>
    <Setter Property="SelectionBrush" Value="{DynamicResource PillBrush}"/>
    <Setter Property="Padding" Value="14,0"/>
    <Setter Property="MinHeight" Value="44"/>
    <Setter Property="FontSize" Value="14"/>
    <Setter Property="FocusVisualStyle" Value="{x:Null}"/>
    <Setter Property="Template">
      <Setter.Value>
        <ControlTemplate TargetType="TextBox">
          <Grid>
            <Border x:Name="B" CornerRadius="8" Background="{TemplateBinding Background}" BorderBrush="{TemplateBinding BorderBrush}" BorderThickness="1"/>
            <Border x:Name="Ring" CornerRadius="8" BorderBrush="{DynamicResource AccentBrush}" BorderThickness="2" Visibility="Collapsed"/>
            <ScrollViewer x:Name="PART_ContentHost" Margin="{TemplateBinding Padding}" VerticalAlignment="Center"/>
          </Grid>
          <ControlTemplate.Triggers>
            <Trigger Property="IsMouseOver" Value="True"><Setter TargetName="B" Property="BorderBrush" Value="{DynamicResource TextBrush}"/></Trigger>
            <Trigger Property="IsKeyboardFocused" Value="True"><Setter TargetName="Ring" Property="Visibility" Value="Visible"/></Trigger>
            <Trigger Property="IsEnabled" Value="False"><Setter Property="Opacity" Value="0.55"/></Trigger>
          </ControlTemplate.Triggers>
        </ControlTemplate>
      </Setter.Value>
    </Setter>
  </Style>

  <!-- the left rail: the page you are on has a pill-shaped highlight -->
  <Style x:Key="PsNav" TargetType="RadioButton">
    <Setter Property="Foreground" Value="{DynamicResource Text2Brush}"/>
    <Setter Property="FontSize" Value="14"/>
    <Setter Property="Cursor" Value="Hand"/>
    <Setter Property="FocusVisualStyle" Value="{StaticResource PsFocusNav}"/>
    <Setter Property="Template">
      <Setter.Value>
        <ControlTemplate TargetType="RadioButton">
          <Grid Height="40" Margin="0,1">
            <Border x:Name="B" CornerRadius="20" Background="Transparent"/>
            <ContentPresenter Margin="16,0,12,0" VerticalAlignment="Center" HorizontalAlignment="Left"/>
          </Grid>
          <ControlTemplate.Triggers>
            <MultiTrigger>
              <MultiTrigger.Conditions><Condition Property="IsMouseOver" Value="True"/><Condition Property="IsChecked" Value="False"/></MultiTrigger.Conditions>
              <Setter TargetName="B" Property="Background" Value="{DynamicResource HoverBrush}"/>
            </MultiTrigger>
            <Trigger Property="IsChecked" Value="True">
              <Setter TargetName="B" Property="Background" Value="{DynamicResource PillBrush}"/>
              <Setter Property="Foreground" Value="{DynamicResource OnPillBrush}"/>
              <Setter Property="FontWeight" Value="SemiBold"/>
            </Trigger>
          </ControlTemplate.Triggers>
        </ControlTemplate>
      </Setter.Value>
    </Setter>
  </Style>

  <!-- a row of exclusive choices -->
  <Style x:Key="PsSegment" TargetType="RadioButton">
    <Setter Property="Foreground" Value="{DynamicResource Text2Brush}"/>
    <Setter Property="FontSize" Value="13"/>
    <Setter Property="Cursor" Value="Hand"/>
    <Setter Property="FocusVisualStyle" Value="{StaticResource PsFocusPill}"/>
    <Setter Property="Template">
      <Setter.Value>
        <ControlTemplate TargetType="RadioButton">
          <Grid>
            <Border x:Name="B" CornerRadius="15" Background="Transparent" Margin="3"/>
            <ContentPresenter Margin="16,7" HorizontalAlignment="Center" VerticalAlignment="Center"/>
          </Grid>
          <ControlTemplate.Triggers>
            <MultiTrigger>
              <MultiTrigger.Conditions><Condition Property="IsMouseOver" Value="True"/><Condition Property="IsChecked" Value="False"/><Condition Property="IsEnabled" Value="True"/></MultiTrigger.Conditions>
              <Setter TargetName="B" Property="Background" Value="{DynamicResource HoverBrush}"/>
            </MultiTrigger>
            <Trigger Property="IsChecked" Value="True">
              <Setter TargetName="B" Property="Background" Value="{DynamicResource PillBrush}"/>
              <Setter Property="Foreground" Value="{DynamicResource OnPillBrush}"/>
              <Setter Property="FontWeight" Value="SemiBold"/>
            </Trigger>
            <Trigger Property="IsEnabled" Value="False"><Setter Property="Opacity" Value="0.45"/><Setter Property="Cursor" Value="Arrow"/></Trigger>
          </ControlTemplate.Triggers>
        </ControlTemplate>
      </Setter.Value>
    </Setter>
  </Style>
</ResourceDictionary>
""";

    private const string ScrollXaml = """
<ResourceDictionary xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation" xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml">
  <Style x:Key="PsScrollTrack" TargetType="RepeatButton">
    <Setter Property="Focusable" Value="False"/>
    <Setter Property="IsTabStop" Value="False"/>
    <Setter Property="Template">
      <Setter.Value><ControlTemplate TargetType="RepeatButton"><Border Background="Transparent"/></ControlTemplate></Setter.Value>
    </Setter>
  </Style>
  <Style x:Key="PsScrollThumb" TargetType="Thumb">
    <Setter Property="Template">
      <Setter.Value>
        <ControlTemplate TargetType="Thumb">
          <Border x:Name="T" CornerRadius="3" Margin="2" Background="{DynamicResource Text3Brush}" Opacity="0.55"/>
          <ControlTemplate.Triggers>
            <Trigger Property="IsMouseOver" Value="True"><Setter TargetName="T" Property="Opacity" Value="1"/></Trigger>
            <Trigger Property="IsDragging" Value="True"><Setter TargetName="T" Property="Opacity" Value="1"/></Trigger>
          </ControlTemplate.Triggers>
        </ControlTemplate>
      </Setter.Value>
    </Setter>
  </Style>
  <ControlTemplate x:Key="PsScrollVertical" TargetType="ScrollBar">
    <Grid Width="10" Background="Transparent">
      <Track x:Name="PART_Track" IsDirectionReversed="True">
        <Track.DecreaseRepeatButton><RepeatButton Command="ScrollBar.PageUpCommand" Style="{StaticResource PsScrollTrack}"/></Track.DecreaseRepeatButton>
        <Track.Thumb><Thumb Style="{StaticResource PsScrollThumb}"/></Track.Thumb>
        <Track.IncreaseRepeatButton><RepeatButton Command="ScrollBar.PageDownCommand" Style="{StaticResource PsScrollTrack}"/></Track.IncreaseRepeatButton>
      </Track>
    </Grid>
  </ControlTemplate>
  <ControlTemplate x:Key="PsScrollHorizontal" TargetType="ScrollBar">
    <Grid Height="10" Background="Transparent">
      <Track x:Name="PART_Track" IsDirectionReversed="False">
        <Track.DecreaseRepeatButton><RepeatButton Command="ScrollBar.PageLeftCommand" Style="{StaticResource PsScrollTrack}"/></Track.DecreaseRepeatButton>
        <Track.Thumb><Thumb Style="{StaticResource PsScrollThumb}"/></Track.Thumb>
        <Track.IncreaseRepeatButton><RepeatButton Command="ScrollBar.PageRightCommand" Style="{StaticResource PsScrollTrack}"/></Track.IncreaseRepeatButton>
      </Track>
    </Grid>
  </ControlTemplate>
  <Style TargetType="ScrollBar">
    <Setter Property="Background" Value="Transparent"/>
    <Setter Property="Template" Value="{StaticResource PsScrollVertical}"/>
    <Style.Triggers>
      <Trigger Property="Orientation" Value="Horizontal"><Setter Property="Template" Value="{StaticResource PsScrollHorizontal}"/></Trigger>
    </Style.Triggers>
  </Style>
</ResourceDictionary>
""";
}
