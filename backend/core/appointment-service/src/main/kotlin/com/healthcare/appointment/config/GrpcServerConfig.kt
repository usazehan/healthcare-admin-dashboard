package com.healthcare.appointment.config

import com.healthcare.appointment.grpc.AppointmentGrpcService
import io.grpc.Server
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
import io.grpc.protobuf.services.ProtoReflectionService
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit

@Configuration(proxyBeanMethods = false)
class GrpcServerConfig(
    service: AppointmentGrpcService,
    @Value("\${grpc.server.address}") address: String,
    @Value("\${grpc.server.port}") port: Int
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val server = NettyServerBuilder.forAddress(InetSocketAddress(address, port))
        .addService(service)
        .addService(ProtoReflectionService.newInstance())
        .build()

    @Bean(destroyMethod = "")
    fun grpcServer(): Server = server.start().also {
        log.info("Appointment gRPC listening on port {}", it.port)
    }

    @PreDestroy
    fun stopServer() {
        server.shutdown()
        try {
            if (!server.awaitTermination(5, TimeUnit.SECONDS)) {
                if (!server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS)) {
                    log.warn("Appointment gRPC shutdown timed out")
                }
            }
        } catch (_: InterruptedException) {
            server.shutdownNow()
            Thread.currentThread().interrupt()
        }
    }
}
