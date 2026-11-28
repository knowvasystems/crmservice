package com.kvs.crm.channel.repo;

import com.kvs.crm.channel.entity.ChannelNumber;
import com.kvs.crm.channel.entity.ChannelNumberId;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ChannelNumberRepository extends JpaRepository<ChannelNumber, ChannelNumberId> {
}
