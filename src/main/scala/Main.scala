import api.alpha.AlphaObjectMapper._
import api.alpha
import api.alpha.alpha
import api.common.FileIO.jsonMapper
import api.common.Token
import api.ember.ember
import api.forecast.solar.SolarForecast
import api.myenergi.MyEnergiObjectMapper.jstatusZReply
import api.myenergi.{myenergi_eddie, myenergi_harvi, myenergi_zappie}
import api.tapo.{Tapo, tapoMiddleMan}
import com.typesafe.config.{Config, ConfigFactory}
import kamon.Kamon
import metrics.KamonMetrics

import java.time.temporal.{ChronoUnit, TemporalUnit}
import java.time.{Duration, Instant, LocalDateTime, OffsetDateTime, ZoneOffset}
import java.util.concurrent.{ScheduledThreadPoolExecutor, TimeUnit}
import com.typesafe.scalalogging.LazyLogging

import java.util.Calendar
import scala.concurrent.duration.MINUTES


object Main extends App with LazyLogging {

  val conf1 = ConfigFactory.defaultApplication()
  val conf2 = ConfigFactory.load()

  logger.info("Variable's")
  val alphaEnabled = conf2.getBoolean("alphaess.enabled")
  val emberEnabled = conf2.getBoolean("ember.enabled")
  val tapoEnabled = conf2.getBoolean("tapo.enabled")
  val myEnergiEnabled = conf2.getBoolean("myenergi.enabled")
  val forecastEnabled = conf2.getBoolean("forecasting.enabled")
  val controlEnabled = conf2.getBoolean("alphaess.allow_control")

  logger.info("KAMON_DATADOG_API_KEY = " + conf2.getString("kamon.datadog.api.api-key"))

  if (alphaEnabled) {
    logger.info("ALPHA_USERNAME = " + conf2.getString("alphaess.username"))
    logger.info("ALPHA_PASSWORD = " + conf2.getString("alphaess.password"))
    logger.info("ALPHA_SYS_SN = " + conf2.getString("alphaess.system_sn"))
    logger.info("ALLOW_CONTROL_OF_BATTERY_CHANGE = " + conf2.getBoolean("alphaess.allow_control"))
  }
  if (emberEnabled) {
    logger.info("EMBER_USERNAME = " + conf2.getString("ember.username"))
    logger.info("EMBER_PASSWORD = " + conf2.getString("ember.password"))
  }
  if (tapoEnabled) {
    logger.info("TAPO_USERNAME = " + conf2.getString("tapo.username"))
    logger.info("TAPO_PASSWORD = " + conf2.getString("tapo.password"))
    logger.info("TAPO_ADDRESSES = " + conf2.getString("tapo.addresses"))
  }
  if (myEnergiEnabled) {
    logger.info("MYENGERI_USERNAME = " + conf2.getString("myenergi.username"))
    logger.info("MYENGERI_PASSWORD = " + conf2.getString("myenergi.password"))
  }
  if (forecastEnabled) {
    logger.info("FORECAST_LAT = " + conf2.getString("forecasting.lat"))
    logger.info("FORECAST_LON = " + conf2.getString("forecasting.lon"))
    logger.info("FORECAST_DEC = " + conf2.getString("forecasting.dec"))
    logger.info("FORECAST_AZ = " + conf2.getString("forecasting.az"))
    logger.info("FORECAST_KWH = " + conf2.getString("forecasting.kwh"))
  }

  var applicationStartTime: Instant = Instant.now()
  var lastMetricCheckTime = applicationStartTime
  var lastHourlyRunCheckTime = applicationStartTime
  startKamon(conf1.withFallback(conf2).resolve())
  val reporterKamon = new KamonMetrics()

  val alpha = new alpha(conf2, reporterKamon)
  val ember = new ember(conf2, reporterKamon)
  val tapo = new tapoMiddleMan(new Tapo(), conf2, reporterKamon)
  val forecast = new SolarForecast(conf2, reporterKamon)
  val myenergi_zappi = new myenergi_zappie(conf2, reporterKamon)
  val myenergi_eddi = new myenergi_eddie(conf2, reporterKamon)
  val myenergi_harvi = new myenergi_harvi(conf2, reporterKamon)
  val systemControl = new api.forecast.solar.SystemControl(alpha,forecast)

  var now = LocalDateTime.now()
 // var TenSecondCycle = new ScheduledThreadPoolExecutor(10)
  var OneHourCycle = new ScheduledThreadPoolExecutor(10)
  var HeartBeatCycle = new ScheduledThreadPoolExecutor(10)
  var metricsExecutor = new ScheduledThreadPoolExecutor(10)


  //sync settings
  alpha.run()
  systemControl.ResetSync()
  RunSystem()

  def RunSystem() {
    try {
      if (alphaEnabled) {
        scheduleCollector("alpha", 10) {
          ember.Run()
        }
      }
    }
    catch {
      case ex: Exception =>
        alpha.token = Token.empty() //it appears that the token should last 2 years , but we get a 401 after a few hours....
        logger.error("ERROR Running alphaEss - cleaning token, Exception : " + ex.printStackTrace());
    }

    try {
      if (tapoEnabled) {
        scheduleCollector("tapo", 10) {
          ember.Run()
        }
      }
    }
    catch {
      case ex: Exception => logger.error("ERROR Running tapo - cleaning token, Exception : " + ex.printStackTrace());
    }

    try {
      if (emberEnabled) {
        scheduleCollector("Ember", 10) {
          ember.Run()
        }
      }
    }
    catch {
      case ex: Exception => logger.error("ERROR Running ember - cleaning token, Exception : " + ex.printStackTrace());
    }

    try {
      if (myEnergiEnabled) {
        scheduleCollector("Zappi", 10) {
          myenergi_zappi.Run()
        }

        scheduleCollector("Eddi", 10) {
          myenergi_eddi.Run()
        }

        scheduleCollector("Harvi", 10) {
          myenergi_harvi.Run()
        }
      }
    }
    catch {
      case ex: Exception => logger.error("ERROR Running myEnergi - cleaning token, Exception : " + ex.printStackTrace());
    }

    try {
      scheduleCollector("EnergyDump", 10) {
        CheckEnergyDump()
      }
    }
    catch {
      case ex: Exception => logger.error("ERROR Running EnergyDumpCheck, Exception : " + ex.printStackTrace());
    }
  }

  ///Thread handling
  def scheduleCollector(
                         name: String,
                         interval: Long
                       )(task: => Unit): Unit = {

    metricsExecutor.scheduleAtFixedRate(
      new Runnable {
        override def run(): Unit = {

          val start = System.nanoTime()

          try {
            task
          } catch {
            case scala.util.control.NonFatal(ex) =>
              logger.error(s"$name collection failed", ex)
          } finally {
            val elapsed =
              (System.nanoTime() - start) / 1000000

            logger.info(
              s"$name completed in ${elapsed}ms"
            )
          }
        }
      },
      1,
      interval,
      TimeUnit.SECONDS
    )
  }


  //--------------------------------------
  //-------------------------------------
  // Hour Event Handling
  //--------------------------------------
  //-------------------------------------

  val HourlyRun = new Runnable {
      override def run(): Unit = {
      logger.info("running hourly Check")

      Calendar.getInstance().get(Calendar.HOUR_OF_DAY) match
      {
        //what do we want to run at what hour/
        case 1  if(forecastEnabled && controlEnabled) => systemControl.setSystemSettingsBasedOnGeneratedForecast()
        case 2  => Handle2amCalls()
        case 6  => Handle6amCalls()
        case 7  => Handle7amCalls()
        case 8  => Handle8amCalls()
        case 9  => Handle9amCalls()
        case 16 if(forecastEnabled) => forecast.getTomorrowForcast()
        case 23 => Handle23amCalls()
        case x:Any => logger.info("current hour is '"+x+"' nothing planned to run")
      }

      lastHourlyRunCheckTime = Instant.now()
    }
  }

  def Handle2amCalls(): Unit =
  {
    if(myEnergiEnabled) {
      myenergi_zappi.DoNightBoost(28,"0600")
      myenergi_zappi.DoNightBoost(28,"0600")
      myenergi_zappi.DoNightBoost(28,"0600") //hasn't run in 3 days - but api call is fine, guessing issues is on the myenregi side
      myenergi_eddi.SetNormalMode()
      myenergi_eddi.SetNormalMode()
      myenergi_eddi.SetNormalMode()
    }
  }

  def Handle6amCalls(): Unit =
  {
    if(forecastEnabled && controlEnabled) {
      //systemControl.EnableBatteryNightCharging()
    }
    if(myEnergiEnabled) {
      myenergi_zappi.SetStopMode()
      myenergi_eddi.SetStopMode()
    }
  }

  def Handle7amCalls(): Unit =
  {//still seeing eddi turned on at this time, a lot of failed events
    if(myEnergiEnabled) {
      myenergi_zappi.SetStopMode()
      myenergi_eddi.SetStopMode()
    }
  }

  def Handle8amCalls(): Unit =
  {//still seeing eddi turned on at this time, a lot of failed events
    if(myEnergiEnabled) {
      myenergi_zappi.SetStopMode()
      myenergi_eddi.SetStopMode()
    }
  }

  def Handle9amCalls(): Unit =
  {//still seeing eddi turned on at this time, a lot of failed events
    if(myEnergiEnabled) {
      myenergi_zappi.SetStopMode()
      myenergi_eddi.SetStopMode()
    }
  }

  def Handle23amCalls(): Unit =
    {
      //always make sure this is enabled for the night charging - seen issue where it gets missed
      if(forecastEnabled){
        PublishSolarForecastNightlySummaryMetrics() // get most up to date metrics before we set battery charge %
      }
    }

  def PublishSolarForecastNightlySummaryMetrics()= {
    try {
      //make sure we have a full days set of data first
      if (applicationStartTime.until(Instant.now(), ChronoUnit.HOURS) > 12) {
        //what was today's solar generation as a percentage of forecasted
        forecast.RunNightlySummaryMetrics(alpha.reporter.DailySolarGeneration)
        logger.info("Publish Daily forecasting Metrics")
      }
      else {
        logger.info("Didn't publish metrics, not a full days worth")
      }
      alpha.resetDailyCounter()
    }
    catch {
      case ex: Exception => logger.info("ERROR: " + ex.toString);
    }
  }

  def CheckEnergyDump(): Unit = {
    try {
      if (controlEnabled) {
        systemControl.canWeDumpExcessEnergyToGrid(alpha.getBatteryPercentage,alpha.getCurrentGridPull)
        systemControl.canWeDumpBatteryToGrid(alpha.getBatteryPercentage)
      }
    }
    catch {
      case ex: Exception => logger.error("ERROR Running SystemControl - cleaning token, Exception : " + ex.printStackTrace());
    }
    lastMetricCheckTime = Instant.now()
  }

  //--------------------------------------
  //-------------------------------------
  // 30 sec EHealth Check Handling
  //--------------------------------------
  //-------------------------------------


  val HeatBeatCheck = new Runnable {
    override def run(): Unit = {
      logger.info("Running HeartBeatCheck")

      if(Instant.now().isAfter(lastMetricCheckTime.plus(1, ChronoUnit.MINUTES)))
      {
        logger.error("We've stopped collecting metric data...")
        logger.info("Stopping... ")
        metricsExecutor.shutdown()
        logger.info("Starting up again... ")
        metricsExecutor = new ScheduledThreadPoolExecutor(10)
        RunSystem()
        logger.info("Running again... ")
      }

      if(Instant.now().isAfter(lastHourlyRunCheckTime.plus(1, ChronoUnit.HOURS).plus(1, ChronoUnit.MINUTES)))
      {
        logger.error("Hourly Run has stopped...")
        logger.info("Stopping... ")
        OneHourCycle.shutdown()
        logger.info("Starting up again... ")
        now = LocalDateTime.now()
        OneHourCycle = new ScheduledThreadPoolExecutor(10)
        OneHourCycle.scheduleAtFixedRate(HourlyRun, Duration.between(now, now.plusHours(1).truncatedTo(ChronoUnit.HOURS)).toMillis+1000, TimeUnit.HOURS.toMillis(1), TimeUnit.MILLISECONDS)
        HourlyRun.run()
        logger.info("Running again... ")
      }
    }
  }

  private def startKamon(config: Config) = {
    logger.info("Starting Kamon reporters...." + config.getStringList("kamon.reporters").toString)
    Kamon.loadModules()
    Kamon.init(config)
  }

  // run at the top of every hour
  OneHourCycle.scheduleAtFixedRate(HourlyRun, Duration.between(now, now.plusHours(1).truncatedTo(ChronoUnit.HOURS)).toMillis+1000, TimeUnit.HOURS.toMillis(1), TimeUnit.MILLISECONDS)
  // run Every 30 seconds
  HeartBeatCycle.scheduleAtFixedRate(HeatBeatCheck, 1, 30, TimeUnit.SECONDS)

}
